using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Windows.Forms;

namespace ExternalEspOverlay;

internal readonly record struct EspItem(
    double X, double Y, double W, double H,
    uint ColorRef, string Label, string Kind,
    int Distance, float Hp, float MaxHp,
    float[]? Corners16, float[]? ClippedEdges,
    string HeldItem = "");

internal readonly record struct EspTrail(
    uint ColorRef, float[] Points,
    bool HasHit, float HitX, float HitY, string HitLabel);

internal sealed record EspFrame(
    int Pid, long Ts, EspItem[] Items, EspTrail[] Trails, long ReceivedTicks);

internal static class Program
{
    private const uint COLORKEY_RGB = 0x00010101;
    private const uint DEFAULT_COLOR_REF = 0x0088FF00; // #00FF88 in BGR
    private const uint DEFAULT_TRAIL_COLOR_REF = 0x00FFFF00; // #00FFFF in BGR
    private const uint COLOR_BADGE_BG = 0x00141414;
    private const uint COLOR_HUD_BG = 0x00181612;
    private const uint COLOR_HUD_BORDER = 0x006A4A28;
    private const uint COLOR_HP_TRACK = 0x00262626;
    private const uint COLOR_HP_GREEN = 0x0066EE22;
    private const uint COLOR_HP_YELLOW = 0x0022CCFF;
    private const uint COLOR_HP_RED = 0x004433FF;
    private const uint COLOR_HP_GOLD = 0x0000D7FF;
    private const uint COLOR_WHITE = 0x00F4F4F4;
    private const uint COLOR_MUTED = 0x00B49C94;
    private const uint COLOR_HELD_CYAN = 0x00F8BD38; // #38BDF8 in BGR
    private const int MAX_PEN_CACHE = 128;

    private const uint WDA_EXCLUDEFROMCAPTURE = 0x00000011;
    private const uint WDA_NONE = 0x00000000;
    private const int LEGACY_PROTOCOL_VERSION = 1;
    private const int SUPPORTED_PROTOCOL_VERSION = 2;
    private const uint LWA_COLORKEY = 0x00000001;
    private const uint WS_POPUP = 0x80000000;
    private const uint WS_EX_TOPMOST = 0x00000008;
    private const uint WS_EX_TRANSPARENT = 0x00000020;
    private const uint WS_EX_TOOLWINDOW = 0x00000080;
    private const uint WS_EX_LAYERED = 0x00080000;
    private const uint WS_EX_NOACTIVATE = 0x08000000;
    private const uint SWP_NOACTIVATE = 0x0010;
    private const uint SWP_SHOWWINDOW = 0x0040;
    private const int SW_HIDE = 0;
    private const uint GA_ROOT = 2;
    private const int WM_DESTROY = 0x0002;
    private const int WM_PAINT = 0x000F;
    private const int WM_CLOSE = 0x0010;
    private const int WM_ERASEBKGND = 0x0014;
    private const int WM_TIMER = 0x0113;
    private const int WM_HOTKEY = 0x0312;
    private const int WM_ESP_FRAME = 0x8001; // WM_APP + 1: event-driven repaint on UDP arrival
    private const int HOTKEY_ID_ESP = 1;
    private const int HOTKEY_ID_MENU = 2;
    private const uint VK_F8 = 0x77;
    private const uint VK_F9 = 0x78;
    private const int TIMER_ID = 1;
    private const uint TIMER_INTERVAL_MS = 32; // Watchdog timer; live frames wake immediately via WM_ESP_FRAME
    private const double STALE_TIMEOUT_MS = 250.0;
    private const int MAX_ITEMS = 512;
    private const int MAX_TRAILS = 16;
    private const int MAX_TRAIL_FLOATS = 512;
    private const int MAX_EDGE_FLOATS = 96;
    private const int SRCCOPY = 0x00CC0020;
    private const int TRANSPARENT_BK = 1;
    private const int NULL_BRUSH = 5;
    private const int PS_SOLID = 0;

    private static readonly (int A, int B)[] CubeEdges =
    [
        (0, 1), (1, 3), (3, 2), (2, 0),
        (4, 5), (5, 7), (7, 6), (6, 4),
        (0, 4), (1, 5), (2, 6), (3, 7)
    ];

    private static readonly IntPtr HWND_TOPMOST = new(-1);
    private static readonly IntPtr DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 = new(-4);

    // Pinned delegate so GC never collects WndProc
    private static readonly WndProcDelegate s_wndProcDelegate = WndProc;

    private static volatile EspFrame? s_latestFrame;
    private static readonly object s_seqLock = new();
    private static int s_lastSeqPid;
    private static long s_lastSeq;
    private static int s_frameNotifyPending;
    private static long s_lastFrameArrivedTicks;
    private static double s_emaFps;
    private static long s_renderedFrameTicks;
    private static long s_configVersion;
    private static long s_renderedConfigVersion;
    private static EspConfig s_config = new();
    private static string s_configPath = EspConfig.DefaultPath;
    private static SettingsForm? s_settingsForm;
    private static bool s_isVisible;
    private static int s_lastX, s_lastY, s_lastW, s_lastH;
    private static IntPtr s_lastZOrderAfter;
    private static int s_cachedPid;
    private static IntPtr s_cachedTargetHwnd;
    private static string? s_targetTitleSubstr;
    private static IntPtr s_overlayHwnd;

    private static IntPtr s_bgBrush;
    private static IntPtr s_badgeBgBrush;
    private static IntPtr s_hudBgBrush;
    private static IntPtr s_hpTrackBrush;
    private static IntPtr s_hpGreenBrush;
    private static IntPtr s_hpYellowBrush;
    private static IntPtr s_hpRedBrush;
    private static IntPtr s_hpGoldBrush;
    private static IntPtr s_font;
    private static uint s_fontDpi;

    private static IntPtr s_memDc;
    private static IntPtr s_backBmp;
    private static IntPtr s_oldBmp;
    private static int s_bmpW;
    private static int s_bmpH;
    private static readonly Dictionary<(int Width, uint ColorRef), IntPtr> s_penCache = new();
    private static readonly StringBuilder s_labelSb = new(128);
    private static readonly List<RECT> s_placedLabels = new(64);
    private static int[] s_drawOrder = new int[256];

    [STAThread]
    public static int Main(string[] args)
    {
        SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        int port = 42069;
        bool selfTest = false;

        for (int i = 0; i < args.Length; i++)
        {
            switch (args[i])
            {
                case "--port" when i + 1 < args.Length && int.TryParse(args[++i], out int p) && p is > 0 and <= 65535:
                    port = p;
                    break;
                case "--target-title" when i + 1 < args.Length:
                    s_targetTitleSubstr = args[++i];
                    break;
                case "--config" when i + 1 < args.Length:
                    s_configPath = args[++i];
                    break;
                case "--self-test":
                    selfTest = true;
                    break;
                case "--help":
                case "-h":
                    Console.WriteLine("Usage: ExternalEspOverlay [--port <N>] [--target-title <substr>] [--config <path>] [--self-test]");
                    return 0;
            }
        }

        if (selfTest)
        {
            int code = RunSelfTest();
            Environment.Exit(code);
            return code;
        }

        s_config = EspConfig.LoadOrCreate(s_configPath);
        // Rewrite once on boot so newly added keys are materialised for the Fabric mod reader.
        s_config.SaveAtomic(s_configPath);

        IntPtr hwnd = CreateOverlayWindow(out int err);
        if (hwnd == IntPtr.Zero)
        {
            Console.Error.WriteLine($"[FATAL] Failed to create overlay window (GetLastError={err}).");
            return 1;
        }
        s_overlayHwnd = hwnd;

        // Configure layered colorkey before SetWindowDisplayAffinity so DWM allocates the redirection surface
        // (window is still hidden so nothing can leak before affinity is verified)
        if (!SetLayeredWindowAttributes(hwnd, COLORKEY_RGB, 255, LWA_COLORKEY))
        {
            int layerErr = Marshal.GetLastWin32Error();
            DestroyWindow(hwnd);
            Console.Error.WriteLine($"[FATAL] SetLayeredWindowAttributes failed (GetLastError={layerErr}).");
            return 3;
        }

        // FAIL-CLOSED: Never show or run without WDA_EXCLUDEFROMCAPTURE
        if (!SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE))
        {
            int affinityErr = Marshal.GetLastWin32Error();
            DestroyWindow(hwnd);
            Console.Error.WriteLine($"[FATAL] SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE) failed (GetLastError={affinityErr}). Exiting to prevent stream leak.");
            return 2;
        }

        // Create Director Menu hidden and fail-closed verify stream-proofing before use
        s_settingsForm = new SettingsForm(s_config, OnConfigModifiedFromUi);
        if (!s_settingsForm.EnsureStreamProof(out int menuAffinityErr))
        {
            s_settingsForm.Dispose();
            DestroyWindow(hwnd);
            Console.Error.WriteLine($"[FATAL] SettingsForm SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE) failed (GetLastError={menuAffinityErr}). Exiting to prevent stream leak.");
            return 4;
        }

        InitGdiResources(GetSafeWindowDpi(hwnd));

        if (!RegisterHotKey(hwnd, HOTKEY_ID_ESP, 0, VK_F8))
            Console.Error.WriteLine($"[WARN] Could not register global hotkey F8 (GetLastError={Marshal.GetLastWin32Error()}).");
        if (!RegisterHotKey(hwnd, HOTKEY_ID_MENU, 0, VK_F9))
            Console.Error.WriteLine($"[WARN] Could not register global hotkey F9 (GetLastError={Marshal.GetLastWin32Error()}).");

        using var cts = new CancellationTokenSource();
        var udpThread = new Thread(() => UdpLoop(port, cts.Token)) { IsBackground = true, Name = "EspUdpListener" };
        udpThread.Start();

        Console.CancelKeyPress += (_, e) =>
        {
            e.Cancel = true;
            PostMessageW(hwnd, WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
        };

        SetTimer(hwnd, TIMER_ID, TIMER_INTERVAL_MS, IntPtr.Zero);

        Console.WriteLine($"[ESP] Stream-proof overlay v2.3 (event-driven, zero-copy JSON) active (WDA_EXCLUDEFROMCAPTURE verified).");
        Console.WriteLine($"[ESP] Config: {s_configPath}");
        Console.WriteLine($"[ESP] Listening on UDP 127.0.0.1:{port} | F8: Toggle ESP | F9: Toggle Menu | Ctrl+C: Quit.");
        if (!string.IsNullOrEmpty(s_targetTitleSubstr))
            Console.WriteLine($"[ESP] Fallback target title filter: \"{s_targetTitleSubstr}\"");

        Application.Run();

        cts.Cancel();
        KillTimer(hwnd, TIMER_ID);
        UnregisterHotKey(hwnd, HOTKEY_ID_ESP);
        UnregisterHotKey(hwnd, HOTKEY_ID_MENU);
        s_settingsForm?.Dispose();
        s_settingsForm = null;
        DisposeGdiResources();
        return 0;
    }

    private static uint GetSafeWindowDpi(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero) return 96;
        try
        {
            uint dpi = GetDpiForWindow(hwnd);
            return dpi >= 72 && dpi <= 480 ? dpi : 96;
        }
        catch
        {
            return 96;
        }
    }

    private static void InitGdiResources(uint dpi = 96)
    {
        s_bgBrush = CreateSolidBrush(COLORKEY_RGB);
        s_badgeBgBrush = CreateSolidBrush(COLOR_BADGE_BG);
        s_hudBgBrush = CreateSolidBrush(COLOR_HUD_BG);
        s_hpTrackBrush = CreateSolidBrush(COLOR_HP_TRACK);
        s_hpGreenBrush = CreateSolidBrush(COLOR_HP_GREEN);
        s_hpYellowBrush = CreateSolidBrush(COLOR_HP_YELLOW);
        s_hpRedBrush = CreateSolidBrush(COLOR_HP_RED);
        s_hpGoldBrush = CreateSolidBrush(COLOR_HP_GOLD);
        EnsureFontForDpi(dpi);
    }

    private static void EnsureFontForDpi(uint dpi)
    {
        if (dpi < 72 || dpi > 480) dpi = 96;
        if (s_font != IntPtr.Zero && s_fontDpi == dpi)
            return;

        DeleteIfValid(ref s_font);
        int height = -Math.Max(12, (int)Math.Round(13.0 * dpi / 96.0));
        s_font = CreateFontW(height, 0, 0, 0, 600, 0, 0, 0, 1, 0, 0, 3 /* NONANTIALIASED_QUALITY */, 0, "Segoe UI");
        s_fontDpi = dpi;
    }

    private static void DisposeGdiResources()
    {
        ReleaseBackbuffer();
        ClearPenCache();
        DeleteIfValid(ref s_bgBrush);
        DeleteIfValid(ref s_badgeBgBrush);
        DeleteIfValid(ref s_hudBgBrush);
        DeleteIfValid(ref s_hpTrackBrush);
        DeleteIfValid(ref s_hpGreenBrush);
        DeleteIfValid(ref s_hpYellowBrush);
        DeleteIfValid(ref s_hpRedBrush);
        DeleteIfValid(ref s_hpGoldBrush);
        DeleteIfValid(ref s_font);
        s_fontDpi = 0;
    }

    private static IntPtr EnsureBackbuffer(IntPtr hdc, int w, int h)
    {
        if (s_memDc != IntPtr.Zero && s_backBmp != IntPtr.Zero && w == s_bmpW && h == s_bmpH)
            return s_memDc;

        ReleaseBackbuffer();

        s_memDc = CreateCompatibleDC(hdc);
        if (s_memDc == IntPtr.Zero)
            return IntPtr.Zero;

        s_backBmp = CreateCompatibleBitmap(hdc, w, h);
        if (s_backBmp == IntPtr.Zero)
        {
            DeleteDC(s_memDc);
            s_memDc = IntPtr.Zero;
            return IntPtr.Zero;
        }

        s_oldBmp = SelectObject(s_memDc, s_backBmp);
        s_bmpW = w;
        s_bmpH = h;
        return s_memDc;
    }

    private static void ReleaseBackbuffer()
    {
        if (s_memDc != IntPtr.Zero)
        {
            if (s_oldBmp != IntPtr.Zero)
            {
                SelectObject(s_memDc, s_oldBmp);
                s_oldBmp = IntPtr.Zero;
            }
            DeleteIfValid(ref s_backBmp);
            DeleteDC(s_memDc);
            s_memDc = IntPtr.Zero;
        }
        else
        {
            DeleteIfValid(ref s_backBmp);
            s_oldBmp = IntPtr.Zero;
        }
        s_bmpW = 0;
        s_bmpH = 0;
    }

    internal static IntPtr GetCachedPen(int width, uint colorRef)
    {
        var key = (width, colorRef);
        if (s_penCache.TryGetValue(key, out IntPtr cached) && cached != IntPtr.Zero)
            return cached;

        if (s_penCache.Count >= MAX_PEN_CACHE)
            ClearPenCache();

        IntPtr pen = CreatePen(PS_SOLID, width, colorRef);
        if (pen != IntPtr.Zero)
            s_penCache[key] = pen;
        return pen;
    }

    private static void ClearPenCache()
    {
        foreach (IntPtr pen in s_penCache.Values)
        {
            if (pen != IntPtr.Zero)
                DeleteObject(pen);
        }
        s_penCache.Clear();
    }

    private static void DeleteIfValid(ref IntPtr handle)
    {
        if (handle != IntPtr.Zero)
        {
            DeleteObject(handle);
            handle = IntPtr.Zero;
        }
    }

    private static void OnConfigModifiedFromUi()
    {
        s_config.SaveAtomic(s_configPath);
        s_configVersion++;
        if (s_overlayHwnd != IntPtr.Zero)
        {
            if (!s_config.EspEnabled)
                HideOverlay(s_overlayHwnd);
            else
                OnTick(s_overlayHwnd, immediatePaint: true);
        }
    }

    private static void ToggleSettingsMenu()
    {
        if (s_settingsForm is null || s_settingsForm.IsDisposed)
            return;

        if (s_settingsForm.Visible)
        {
            s_settingsForm.CommitPendingHitboxText();
            s_settingsForm.ValidateChildren();
            s_settingsForm.FlushPendingSave();
            s_settingsForm.Hide();
            Console.WriteLine("[ESP] Director Menu HIDDEN (F9)");
        }
        else
        {
            if (!s_settingsForm.EnsureStreamProof(out int err))
            {
                Console.Error.WriteLine($"[FATAL] Refusing to open Director Menu: WDA_EXCLUDEFROMCAPTURE failed (GetLastError={err}).");
                return;
            }
            s_settingsForm.SyncFromConfig();
            s_settingsForm.Show();
            s_settingsForm.BringToFront();
            s_settingsForm.Activate();
            SetForegroundWindow(s_settingsForm.Handle);
            Console.WriteLine("[ESP] Director Menu SHOWN (F9)");
            if (s_overlayHwnd != IntPtr.Zero)
                OnTick(s_overlayHwnd, immediatePaint: true);
        }
    }

    private static IntPtr CreateOverlayWindow(out int lastError)
    {
        IntPtr hInstance = GetModuleHandleW(null);
        const string className = "ExternalEspOverlayClass";

        var wc = new WNDCLASSEXW
        {
            cbSize = (uint)Marshal.SizeOf<WNDCLASSEXW>(),
            lpfnWndProc = Marshal.GetFunctionPointerForDelegate(s_wndProcDelegate),
            hInstance = hInstance,
            lpszClassName = className
        };

        if (RegisterClassExW(ref wc) == 0)
        {
            int regErr = Marshal.GetLastWin32Error();
            if (regErr != 1410) // ERROR_CLASS_ALREADY_EXISTS
            {
                lastError = regErr;
                return IntPtr.Zero;
            }
        }

        uint exStyle = WS_EX_TOPMOST | WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE;
        IntPtr hwnd = CreateWindowExW(exStyle, className, "ExternalEspOverlay", WS_POPUP,
            0, 0, 1, 1, IntPtr.Zero, IntPtr.Zero, hInstance, IntPtr.Zero);
        lastError = hwnd == IntPtr.Zero ? Marshal.GetLastWin32Error() : 0;
        return hwnd;
    }

    private static void UdpLoop(int port, CancellationToken ct)
    {
        try
        {
            using var udp = new UdpClient(new IPEndPoint(IPAddress.Loopback, port));
            udp.Client.ReceiveBufferSize = 262_144;
            using var reg = ct.Register(() => udp.Close());
            byte[] recvBuf = new byte[65_536];

            while (!ct.IsCancellationRequested)
            {
                int received;
                try
                {
                    received = udp.Client.Receive(recvBuf);
                }
                catch (SocketException) when (ct.IsCancellationRequested) { break; }
                catch (ObjectDisposedException) { break; }
                catch { continue; }

                if (received <= 0) continue;

                long nowTicks = Stopwatch.GetTimestamp();
                EspFrame? frame = ParsePacket(recvBuf.AsSpan(0, received), nowTicks);
                if (frame is null) continue;

                long prevTicks = Interlocked.Exchange(ref s_lastFrameArrivedTicks, nowTicks);
                if (prevTicks > 0 && nowTicks > prevTicks)
                {
                    double dtSec = (double)(nowTicks - prevTicks) / Stopwatch.Frequency;
                    if (dtSec > 0.0005 && dtSec < 0.5)
                    {
                        double instFps = 1.0 / dtSec;
                        double prevEma = Volatile.Read(ref s_emaFps);
                        double nextEma = prevEma <= 0.1 ? instFps : prevEma * 0.85 + instFps * 0.15;
                        Volatile.Write(ref s_emaFps, nextEma);
                    }
                }

                s_latestFrame = frame;

                IntPtr hwnd = s_overlayHwnd;
                if (hwnd != IntPtr.Zero && Interlocked.Exchange(ref s_frameNotifyPending, 1) == 0)
                {
                    PostMessageW(hwnd, WM_ESP_FRAME, IntPtr.Zero, IntPtr.Zero);
                }
            }
        }
        catch (Exception ex) when (!ct.IsCancellationRequested)
        {
            Console.Error.WriteLine($"[ERROR] UDP listener failed on 127.0.0.1:{port}: {ex.Message}");
        }
    }

    internal static void ResetSeqTracker()
    {
        lock (s_seqLock)
        {
            s_lastSeqPid = 0;
            s_lastSeq = 0;
        }
    }

    internal static EspFrame? ParsePacket(ReadOnlySpan<byte> utf8, long receivedTicks)
    {
        if (utf8.IsEmpty) return null;
        try
        {
            var reader = new Utf8JsonReader(utf8, isFinalBlock: true, state: default);
            if (!reader.Read() || reader.TokenType != JsonTokenType.StartObject)
                return null;

            int pid = 0;
            long ts = 0;
            bool hasVersion = false;
            int version = 0;
            bool hasSeq = false;
            long seq = 0;
            bool hasItems = false;
            List<EspItem>? items = null;
            List<EspTrail>? trails = null;

            while (reader.Read() && reader.TokenType != JsonTokenType.EndObject)
            {
                if (reader.TokenType != JsonTokenType.PropertyName)
                    return null;

                if (reader.ValueTextEquals("pid"u8))
                {
                    if (!reader.Read()) return null;
                    if (reader.TokenType == JsonTokenType.Number && reader.TryGetInt32(out int p) && p > 0)
                        pid = p;
                    else
                        reader.Skip();
                }
                else if (reader.ValueTextEquals("ts"u8))
                {
                    if (!reader.Read()) return null;
                    if (reader.TokenType == JsonTokenType.Number && reader.TryGetInt64(out long t))
                        ts = t;
                    else
                        reader.Skip();
                }
                else if (reader.ValueTextEquals("v"u8))
                {
                    if (!reader.Read()) return null;
                    if (reader.TokenType == JsonTokenType.Number && reader.TryGetInt32(out int v))
                    {
                        hasVersion = true;
                        version = v;
                    }
                    else
                    {
                        reader.Skip();
                    }
                }
                else if (reader.ValueTextEquals("seq"u8))
                {
                    if (!reader.Read()) return null;
                    if (reader.TokenType == JsonTokenType.Number && reader.TryGetInt64(out long s))
                    {
                        hasSeq = true;
                        seq = s;
                    }
                    else
                    {
                        reader.Skip();
                    }
                }
                else if (reader.ValueTextEquals("items"u8))
                {
                    if (!reader.Read()) return null;
                    if (reader.TokenType != JsonTokenType.StartArray)
                        return null;
                    hasItems = true;
                    items = ReadItemsArray(ref reader);
                }
                else if (reader.ValueTextEquals("trails"u8))
                {
                    if (!reader.Read()) return null;
                    if (reader.TokenType == JsonTokenType.StartArray)
                        trails = ReadTrailsArray(ref reader);
                    else
                        reader.Skip();
                }
                else
                {
                    if (!reader.Read()) return null;
                    reader.Skip();
                }
            }

            if (!hasItems)
                return null;

            // Protocol guard: reject unknown future versions and replayed/out-of-order frames.
            if (hasVersion && (version < LEGACY_PROTOCOL_VERSION || version > SUPPORTED_PROTOCOL_VERSION))
                return null;

            if (hasSeq)
            {
                lock (s_seqLock)
                {
                    // Reset sequence baseline cleanly when a new Minecraft PID starts sending.
                    if (pid > 0 && s_lastSeqPid > 0 && pid != s_lastSeqPid)
                    {
                        s_lastSeqPid = pid;
                        s_lastSeq = seq;
                    }
                    else
                    {
                        if (seq <= s_lastSeq)
                            return null;
                        s_lastSeq = seq;
                        if (pid > 0)
                            s_lastSeqPid = pid;
                    }
                }
            }

            return new EspFrame(
                pid,
                ts,
                items is { Count: > 0 } ? items.ToArray() : Array.Empty<EspItem>(),
                trails is { Count: > 0 } ? trails.ToArray() : Array.Empty<EspTrail>(),
                receivedTicks);
        }
        catch
        {
            return null;
        }
    }

    private static List<EspItem> ReadItemsArray(ref Utf8JsonReader reader)
    {
        var list = new List<EspItem>(32);
        while (reader.Read() && reader.TokenType != JsonTokenType.EndArray)
        {
            if (list.Count >= MAX_ITEMS || reader.TokenType != JsonTokenType.StartObject)
            {
                reader.Skip();
                continue;
            }

            bool hasX = false, hasY = false, hasW = false, hasH = false;
            double x = 0, y = 0, w = 0, h = 0;
            uint colorRef = DEFAULT_COLOR_REF;
            string label = string.Empty;
            string kind = string.Empty;
            int dist = 0;
            float hp = 0f, maxHp = 0f;
            float[]? corners16 = null;
            float[]? clippedEdges = null;
            string heldItem = string.Empty;

            while (reader.Read() && reader.TokenType != JsonTokenType.EndObject)
            {
                if (reader.TokenType != JsonTokenType.PropertyName)
                    break;

                if (reader.ValueTextEquals("x"u8))
                {
                    if (!reader.Read()) break;
                    hasX = TryReadFiniteDouble(ref reader, out x);
                }
                else if (reader.ValueTextEquals("y"u8))
                {
                    if (!reader.Read()) break;
                    hasY = TryReadFiniteDouble(ref reader, out y);
                }
                else if (reader.ValueTextEquals("w"u8))
                {
                    if (!reader.Read()) break;
                    hasW = TryReadFiniteDouble(ref reader, out w);
                }
                else if (reader.ValueTextEquals("h"u8))
                {
                    if (!reader.Read()) break;
                    hasH = TryReadFiniteDouble(ref reader, out h);
                }
                else if (reader.ValueTextEquals("c"u8))
                {
                    if (!reader.Read()) break;
                    if (reader.TokenType == JsonTokenType.String)
                        colorRef = ParseHexColorRef(reader.GetString());
                    else
                        reader.Skip();
                }
                else if (reader.ValueTextEquals("l"u8))
                {
                    if (!reader.Read()) break;
                    if (reader.TokenType == JsonTokenType.String)
                    {
                        label = reader.GetString() ?? string.Empty;
                        if (label.Length > 64) label = label[..64];
                    }
                    else
                    {
                        reader.Skip();
                    }
                }
                else if (reader.ValueTextEquals("k"u8))
                {
                    if (!reader.Read()) break;
                    if (reader.TokenType == JsonTokenType.String)
                        kind = reader.GetString() ?? string.Empty;
                    else
                        reader.Skip();
                }
                else if (reader.ValueTextEquals("d"u8))
                {
                    if (!reader.Read()) break;
                    if (TryReadFiniteDouble(ref reader, out double dVal) && dVal > 0)
                        dist = (int)Math.Round(dVal);
                }
                else if (reader.ValueTextEquals("hp"u8))
                {
                    if (!reader.Read()) break;
                    if (TryReadFiniteDouble(ref reader, out double hpVal) && hpVal > 0)
                        hp = (float)hpVal;
                }
                else if (reader.ValueTextEquals("mhp"u8))
                {
                    if (!reader.Read()) break;
                    if (TryReadFiniteDouble(ref reader, out double mhpVal) && mhpVal > 0)
                        maxHp = (float)mhpVal;
                }
                else if (reader.ValueTextEquals("it"u8))
                {
                    if (!reader.Read()) break;
                    if (reader.TokenType == JsonTokenType.String)
                    {
                        heldItem = reader.GetString() ?? string.Empty;
                        if (heldItem.Length > 48) heldItem = heldItem[..48];
                    }
                    else
                    {
                        reader.Skip();
                    }
                }
                else if (reader.ValueTextEquals("p"u8))
                {
                    if (!reader.Read()) break;
                    corners16 = TryReadFloatArray(ref reader, exactLen: 16, maxLen: 16, multipleOf: 16);
                }
                else if (reader.ValueTextEquals("e"u8))
                {
                    if (!reader.Read()) break;
                    clippedEdges = TryReadFloatArray(ref reader, exactLen: -1, maxLen: MAX_EDGE_FLOATS, multipleOf: 4);
                }
                else
                {
                    if (!reader.Read()) break;
                    reader.Skip();
                }
            }

            if (!hasX || !hasY || !hasW || !hasH || w < 0 || h < 0)
                continue;

            double x1 = Math.Clamp(x, 0.0, 1.0);
            double y1 = Math.Clamp(y, 0.0, 1.0);
            double x2 = Math.Clamp(x + w, 0.0, 1.0);
            double y2 = Math.Clamp(y + h, 0.0, 1.0);
            double cw = x2 - x1;
            double ch = y2 - y1;
            if (cw <= 0.0 && ch <= 0.0)
                continue;

            if (corners16 is not null)
                clippedEdges = null;

            list.Add(new EspItem(x1, y1, cw, ch, colorRef, label, kind, dist, hp, maxHp, corners16, clippedEdges, heldItem));
        }
        return list;
    }

    private static List<EspTrail> ReadTrailsArray(ref Utf8JsonReader reader)
    {
        var list = new List<EspTrail>(4);
        while (reader.Read() && reader.TokenType != JsonTokenType.EndArray)
        {
            if (list.Count >= MAX_TRAILS || reader.TokenType != JsonTokenType.StartObject)
            {
                reader.Skip();
                continue;
            }

            uint colorRef = DEFAULT_TRAIL_COLOR_REF;
            float[]? pts = null;
            float[]? hit = null;
            string hitLabel = string.Empty;

            while (reader.Read() && reader.TokenType != JsonTokenType.EndObject)
            {
                if (reader.TokenType != JsonTokenType.PropertyName)
                    break;

                if (reader.ValueTextEquals("c"u8))
                {
                    if (!reader.Read()) break;
                    if (reader.TokenType == JsonTokenType.String)
                        colorRef = ParseHexColorRef(reader.GetString());
                    else
                        reader.Skip();
                }
                else if (reader.ValueTextEquals("pts"u8))
                {
                    if (!reader.Read()) break;
                    pts = TryReadFloatArray(ref reader, exactLen: -1, maxLen: MAX_TRAIL_FLOATS, multipleOf: 2);
                }
                else if (reader.ValueTextEquals("hit"u8))
                {
                    if (!reader.Read()) break;
                    hit = TryReadFloatArray(ref reader, exactLen: 2, maxLen: 2, multipleOf: 2);
                }
                else if (reader.ValueTextEquals("hl"u8))
                {
                    if (!reader.Read()) break;
                    if (reader.TokenType == JsonTokenType.String)
                    {
                        hitLabel = reader.GetString() ?? string.Empty;
                        if (hitLabel.Length > 64) hitLabel = hitLabel[..64];
                    }
                    else
                    {
                        reader.Skip();
                    }
                }
                else
                {
                    if (!reader.Read()) break;
                    reader.Skip();
                }
            }

            if ((pts is null || pts.Length < 4) && hit is null)
                continue;

            list.Add(new EspTrail(
                colorRef,
                pts ?? Array.Empty<float>(),
                hit is not null,
                hit is not null ? hit[0] : 0f,
                hit is not null ? hit[1] : 0f,
                hitLabel));
        }
        return list;
    }

    private static bool TryReadFiniteDouble(ref Utf8JsonReader reader, out double value)
    {
        value = 0;
        if (reader.TokenType != JsonTokenType.Number)
        {
            reader.Skip();
            return false;
        }
        if (!reader.TryGetDouble(out double d) || !double.IsFinite(d))
            return false;
        value = d;
        return true;
    }

    private static float[]? TryReadFloatArray(ref Utf8JsonReader reader, int exactLen, int maxLen, int multipleOf)
    {
        if (reader.TokenType != JsonTokenType.StartArray)
        {
            reader.Skip();
            return null;
        }

        int cap = exactLen > 0 ? exactLen : Math.Min(maxLen, 64);
        var buf = new List<float>(cap);
        bool valid = true;
        int totalSeen = 0;

        while (reader.Read() && reader.TokenType != JsonTokenType.EndArray)
        {
            totalSeen++;
            if (!valid)
            {
                reader.Skip();
                continue;
            }
            if (reader.TokenType != JsonTokenType.Number || !reader.TryGetDouble(out double d) || !double.IsFinite(d))
            {
                valid = false;
                reader.Skip();
                continue;
            }
            if (buf.Count < maxLen)
                buf.Add((float)d);
        }

        if (!valid || totalSeen == 0)
            return null;
        if (exactLen > 0 && totalSeen != exactLen)
            return null;

        int usable = (buf.Count / multipleOf) * multipleOf;
        if (usable < multipleOf)
            return null;

        var result = new float[usable];
        buf.CopyTo(0, result, 0, usable);
        return result;
    }

    internal static uint ParseHexColorRef(string? hex)
    {
        if (string.IsNullOrWhiteSpace(hex)) return DEFAULT_COLOR_REF;
        ReadOnlySpan<char> s = hex.AsSpan().Trim();
        if (s.StartsWith("#")) s = s[1..];
        if (s.Length != 6) return DEFAULT_COLOR_REF;

        if (!byte.TryParse(s[0..2], NumberStyles.HexNumber, null, out byte r) ||
            !byte.TryParse(s[2..4], NumberStyles.HexNumber, null, out byte g) ||
            !byte.TryParse(s[4..6], NumberStyles.HexNumber, null, out byte b))
            return DEFAULT_COLOR_REF;

        uint colorRef = (uint)(r | (g << 8) | (b << 16));
        return colorRef == COLORKEY_RGB ? 0x00020202u : colorRef;
    }

    private static IntPtr WndProc(IntPtr hwnd, uint msg, IntPtr wParam, IntPtr lParam)
    {
        switch (msg)
        {
            case WM_ESP_FRAME:
                Volatile.Write(ref s_frameNotifyPending, 0);
                OnTick(hwnd, immediatePaint: true);
                return IntPtr.Zero;

            case WM_TIMER when wParam == (IntPtr)TIMER_ID:
                OnTick(hwnd, immediatePaint: false);
                return IntPtr.Zero;

            case WM_HOTKEY when wParam == (IntPtr)HOTKEY_ID_ESP:
                s_config.EspEnabled = !s_config.EspEnabled;
                s_config.SaveAtomic(s_configPath);
                s_configVersion++;
                s_settingsForm?.SyncFromConfig();
                Console.WriteLine($"[ESP] Overlay {(s_config.EspEnabled ? "ENABLED" : "DISABLED")} (F8)");
                if (!s_config.EspEnabled)
                    HideOverlay(hwnd);
                else
                    OnTick(hwnd, immediatePaint: true);
                return IntPtr.Zero;

            case WM_HOTKEY when wParam == (IntPtr)HOTKEY_ID_MENU:
                ToggleSettingsMenu();
                return IntPtr.Zero;

            case WM_ERASEBKGND:
                return (IntPtr)1;

            case WM_PAINT:
                OnPaint(hwnd);
                return IntPtr.Zero;

            case WM_CLOSE:
                DestroyWindow(hwnd);
                return IntPtr.Zero;

            case WM_DESTROY:
                Application.ExitThread();
                return IntPtr.Zero;

            default:
                return DefWindowProcW(hwnd, msg, wParam, lParam);
        }
    }

    private static bool IsSettingsMenuForeground(IntPtr fg)
    {
        if (fg == IntPtr.Zero || s_settingsForm is null || s_settingsForm.IsDisposed || !s_settingsForm.Visible)
            return false;
        IntPtr menuHandle = s_settingsForm.Handle;
        return fg == menuHandle || GetAncestor(fg, GA_ROOT) == menuHandle;
    }

    private static bool EnsureOverlayStreamProof(IntPtr hwnd)
    {
        if (GetWindowDisplayAffinity(hwnd, out uint affinity) && affinity == WDA_EXCLUDEFROMCAPTURE)
            return true;

        // DWM/driver restarts can silently drop the affinity. Re-apply, then read it back.
        if (!SetWindowDisplayAffinity(hwnd, WDA_EXCLUDEFROMCAPTURE))
            return false;
        return GetWindowDisplayAffinity(hwnd, out uint restored)
            && restored == WDA_EXCLUDEFROMCAPTURE;
    }

    private static void OnTick(IntPtr hwnd, bool immediatePaint)
    {
        if (!EnsureOverlayStreamProof(hwnd))
        {
            HideOverlay(hwnd);
            Console.Error.WriteLine($"[FATAL] Overlay lost WDA_EXCLUDEFROMCAPTURE and could not restore it (GetLastError={Marshal.GetLastWin32Error()}). Exiting to prevent stream leak.");
            PostMessageW(hwnd, WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
            return;
        }

        if (s_settingsForm is { IsDisposed: false, Visible: true } && !s_settingsForm.VerifyStillStreamProof())
        {
            s_settingsForm.Hide();
            Console.Error.WriteLine("[FATAL] Director Menu lost WDA_EXCLUDEFROMCAPTURE. Hiding it to prevent stream leak.");
        }

        if (!s_config.EspEnabled)
        {
            HideOverlay(hwnd);
            return;
        }

        EspFrame? frame = s_latestFrame;
        bool isStale = frame is null ||
            (Stopwatch.GetTimestamp() - frame.ReceivedTicks) * 1000.0 / Stopwatch.Frequency > STALE_TIMEOUT_MS;

        IntPtr fg = GetForegroundWindow();
        bool menuIsForeground = IsSettingsMenuForeground(fg);

        IntPtr target = ResolveTargetHwnd(frame?.Pid ?? 0);
        if (target == IntPtr.Zero && menuIsForeground && s_cachedTargetHwnd != IntPtr.Zero &&
            IsWindow(s_cachedTargetHwnd) && IsWindowVisible(s_cachedTargetHwnd))
        {
            target = s_cachedTargetHwnd;
        }

        if (target == IntPtr.Zero ||
            !IsWindow(target) ||
            !IsWindowVisible(target) ||
            IsIconic(target) ||
            (fg != target && !menuIsForeground))
        {
            HideOverlay(hwnd);
            return;
        }

        if (!GetClientRect(target, out RECT rc))
        {
            HideOverlay(hwnd);
            return;
        }

        int width = rc.Right - rc.Left;
        int height = rc.Bottom - rc.Top;
        if (width <= 0 || height <= 0)
        {
            HideOverlay(hwnd);
            return;
        }

        var pt = new POINT { X = 0, Y = 0 };
        if (!ClientToScreen(target, ref pt))
        {
            HideOverlay(hwnd);
            return;
        }

        // Keep overlay topmost, but tucked cleanly behind the Director Menu when the menu is open
        IntPtr insertAfter = s_settingsForm is { IsDisposed: false, Visible: true }
            ? s_settingsForm.Handle
            : HWND_TOPMOST;

        bool geomChanged = !s_isVisible || pt.X != s_lastX || pt.Y != s_lastY ||
                           width != s_lastW || height != s_lastH || insertAfter != s_lastZOrderAfter;
        if (geomChanged)
        {
            SetWindowPos(hwnd, insertAfter, pt.X, pt.Y, width, height, SWP_NOACTIVATE | SWP_SHOWWINDOW);
            s_lastX = pt.X;
            s_lastY = pt.Y;
            s_lastW = width;
            s_lastH = height;
            s_lastZOrderAfter = insertAfter;
            s_isVisible = true;
            EnsureFontForDpi(GetSafeWindowDpi(hwnd));
        }

        long activeTicks = isStale ? 0 : frame!.ReceivedTicks;
        if (geomChanged || activeTicks != s_renderedFrameTicks || s_configVersion != s_renderedConfigVersion)
        {
            s_renderedFrameTicks = activeTicks;
            s_renderedConfigVersion = s_configVersion;
            InvalidateRect(hwnd, IntPtr.Zero, false);
            if (immediatePaint)
                UpdateWindow(hwnd);
        }
    }

    private static void HideOverlay(IntPtr hwnd)
    {
        if (!s_isVisible) return;
        ShowWindow(hwnd, SW_HIDE);
        s_isVisible = false;
    }

    private static IntPtr ResolveTargetHwnd(int pid)
    {
        if (pid > 0)
        {
            if (pid == s_cachedPid && s_cachedTargetHwnd != IntPtr.Zero &&
                IsWindow(s_cachedTargetHwnd) && IsWindowVisible(s_cachedTargetHwnd))
            {
                GetWindowThreadProcessId(s_cachedTargetHwnd, out uint curPid);
                if ((int)curPid == pid)
                    return s_cachedTargetHwnd;
            }

            IntPtr found = FindWindowByPid(pid);
            if (found != IntPtr.Zero)
            {
                s_cachedPid = pid;
                s_cachedTargetHwnd = found;
                return found;
            }
        }

        if (!string.IsNullOrEmpty(s_targetTitleSubstr))
        {
            if (s_cachedTargetHwnd != IntPtr.Zero && IsWindow(s_cachedTargetHwnd) && IsWindowVisible(s_cachedTargetHwnd))
            {
                string title = GetWindowTitle(s_cachedTargetHwnd);
                if (title.Contains(s_targetTitleSubstr, StringComparison.OrdinalIgnoreCase))
                    return s_cachedTargetHwnd;
            }

            IntPtr found = FindWindowByTitle(s_targetTitleSubstr);
            if (found != IntPtr.Zero)
            {
                s_cachedPid = 0;
                s_cachedTargetHwnd = found;
                return found;
            }
        }

        return IntPtr.Zero;
    }

    private static IntPtr FindWindowByPid(int targetPid)
    {
        IntPtr result = IntPtr.Zero;
        IntPtr menuHwnd = s_settingsForm is { IsDisposed: false, IsHandleCreated: true } ? s_settingsForm.Handle : IntPtr.Zero;
        EnumWindows((h, _) =>
        {
            if (h == s_overlayHwnd || h == menuHwnd || !IsWindowVisible(h)) return true;
            if ((GetWindowLongW(h, -20 /* GWL_EXSTYLE */) & WS_EX_TOOLWINDOW) != 0) return true;
            GetWindowThreadProcessId(h, out uint pid);
            if ((int)pid != targetPid) return true;
            if (!GetClientRect(h, out RECT rc) || rc.Right - rc.Left <= 0 || rc.Bottom - rc.Top <= 0) return true;
            result = h;
            return false;
        }, IntPtr.Zero);
        return result;
    }

    private static IntPtr FindWindowByTitle(string substr)
    {
        IntPtr result = IntPtr.Zero;
        IntPtr menuHwnd = s_settingsForm is { IsDisposed: false, IsHandleCreated: true } ? s_settingsForm.Handle : IntPtr.Zero;
        EnumWindows((h, _) =>
        {
            if (h == s_overlayHwnd || h == menuHwnd || !IsWindowVisible(h)) return true;
            if ((GetWindowLongW(h, -20 /* GWL_EXSTYLE */) & WS_EX_TOOLWINDOW) != 0) return true;
            string title = GetWindowTitle(h);
            if (!title.Contains(substr, StringComparison.OrdinalIgnoreCase)) return true;
            result = h;
            return false;
        }, IntPtr.Zero);
        return result;
    }

    private static string GetWindowTitle(IntPtr hwnd)
    {
        int len = GetWindowTextLengthW(hwnd);
        if (len <= 0) return string.Empty;
        var sb = new StringBuilder(len + 1);
        GetWindowTextW(hwnd, sb, sb.Capacity);
        return sb.ToString();
    }

    internal static bool ShouldRenderKind(string kind)
    {
        if (string.IsNullOrEmpty(kind)) return true;
        return kind.ToLowerInvariant() switch
        {
            "waypoint" => true,
            "player" => s_config.ShowPlayers,
            "hostile" => s_config.ShowHostiles,
            "passive" or "mob" => s_config.ShowPassives,
            "item" => s_config.ShowItems,
            "storage" => s_config.ShowStorage,
            "block" => s_config.BlockEsp,
            "lava" => s_config.LavaEsp,
            _ => true
        };
    }

    private static int RenderLayerRank(string kind)
    {
        // Lower rank draws first (back); higher rank draws last (front/on top).
        if (string.IsNullOrEmpty(kind)) return 2;
        return kind.ToLowerInvariant() switch
        {
            "lava" => 0,
            "block" => 1,
            "storage" => 2,
            "item" => 3,
            "mob" or "passive" => 4,
            "hostile" => 5,
            "player" => 6,
            "waypoint" => 7,
            _ => 2
        };
    }

    private static bool IsTracerTargetKind(string kind) =>
        kind.Equals("player", StringComparison.OrdinalIgnoreCase) ||
        kind.Equals("waypoint", StringComparison.OrdinalIgnoreCase) ||
        kind.Equals("storage", StringComparison.OrdinalIgnoreCase);

    private static int BuildSortedDrawOrder(EspItem[] items)
    {
        int n = items.Length;
        if (s_drawOrder.Length < n)
            s_drawOrder = new int[Math.Max(n, s_drawOrder.Length * 2)];

        int count = 0;
        for (int i = 0; i < n; i++)
        {
            if (ShouldRenderKind(items[i].Kind))
                s_drawOrder[count++] = i;
        }

        if (count > 1)
        {
            Array.Sort(s_drawOrder, 0, count, Comparer<int>.Create((ia, ib) =>
            {
                ref readonly EspItem a = ref items[ia];
                ref readonly EspItem b = ref items[ib];
                int layerCmp = RenderLayerRank(a.Kind).CompareTo(RenderLayerRank(b.Kind));
                if (layerCmp != 0) return layerCmp;
                // Farther items draw first so nearer items appear cleanly on top.
                return b.Distance.CompareTo(a.Distance);
            }));
        }
        return count;
    }

    private static void OnPaint(IntPtr hwnd)
    {
        IntPtr hdc = BeginPaint(hwnd, out PAINTSTRUCT ps);
        try
        {
            if (!GetClientRect(hwnd, out RECT rc)) return;
            int w = rc.Right - rc.Left;
            int h = rc.Bottom - rc.Top;
            if (w <= 0 || h <= 0) return;

            IntPtr memDc = EnsureBackbuffer(hdc, w, h);
            if (memDc == IntPtr.Zero) return;

            FillRect(memDc, ref rc, s_bgBrush);

            EspFrame? frame = s_latestFrame;
            bool isStale = frame is null ||
                (Stopwatch.GetTimestamp() - frame.ReceivedTicks) * 1000.0 / Stopwatch.Frequency > STALE_TIMEOUT_MS;

            int visibleItems = 0;
            if (s_config.EspEnabled)
            {
                SetBkMode(memDc, TRANSPARENT_BK);
                IntPtr oldFont = s_font != IntPtr.Zero ? SelectObject(memDc, s_font) : IntPtr.Zero;
                IntPtr oldBrush = SelectObject(memDc, GetStockObject(NULL_BRUSH));

                if (!isStale && (frame!.Items.Length > 0 || frame.Trails.Length > 0))
                {
                    int drawCount = BuildSortedDrawOrder(frame.Items);
                    visibleItems = drawCount;

                    // 1. Render Projectile Trajectories first (underneath tracers/boxes/nametags)
                    if (s_config.Trajectories && frame.Trails.Length > 0)
                    {
                        foreach (var trail in frame.Trails)
                            DrawTrail(memDc, w, h, trail);
                    }

                    // 2. Render Snapline Tracers in depth-sorted order (far-to-near)
                    if (s_config.Tracers && drawCount > 0)
                    {
                        bool fromCenter = EspConfig.NormalizeTracerOrigin(s_config.TracerOrigin) == EspConfig.TracerCenter;
                        double startX = w * 0.5;
                        double startY = fromCenter ? h * 0.5 : h * 0.96;
                        for (int idx = 0; idx < drawCount; idx++)
                        {
                            ref readonly EspItem item = ref frame.Items[s_drawOrder[idx]];
                            if (!IsTracerTargetKind(item.Kind))
                                continue;

                            int bx = (int)Math.Round(item.X * w);
                            int by = (int)Math.Round(item.Y * h);
                            int bw = Math.Max(4, (int)Math.Round(item.W * w));
                            int bh = Math.Max(4, (int)Math.Round(item.H * h));

                            IntPtr tracerPen = GetCachedPen(1, item.ColorRef);
                            IntPtr oldPen = SelectObject(memDc, tracerPen);
                            try
                            {
                                DrawClippedLine(memDc, startX, startY, bx + bw * 0.5, by + bh, w, h);
                            }
                            finally
                            {
                                SelectObject(memDc, oldPen);
                            }
                        }
                    }

                    // 3. Render 3D/2D Boxes back-to-front
                    for (int idx = 0; idx < drawCount; idx++)
                    {
                        ref readonly EspItem item = ref frame.Items[s_drawOrder[idx]];
                        int bx = (int)Math.Round(item.X * w);
                        int by = (int)Math.Round(item.Y * h);
                        int bw = Math.Max(4, (int)Math.Round(item.W * w));
                        int bh = Math.Max(4, (int)Math.Round(item.H * h));
                        DrawItemBox(memDc, w, h, item, bx, by, bw, bh);
                    }

                    // 4. Render Labels / Nametags with screen-space decluttering (high-priority placed first)
                    s_placedLabels.Clear();
                    for (int idx = drawCount - 1; idx >= 0; idx--)
                    {
                        ref readonly EspItem item = ref frame.Items[s_drawOrder[idx]];
                        int bx = (int)Math.Round(item.X * w);
                        int by = (int)Math.Round(item.Y * h);
                        int bw = Math.Max(4, (int)Math.Round(item.W * w));

                        if (item.Kind.Equals("player", StringComparison.OrdinalIgnoreCase))
                        {
                            if (s_config.Nametags)
                                DrawPlayerNametag(memDc, w, h, item, bx, by, bw);
                        }
                        else if (item.Kind.Equals("waypoint", StringComparison.OrdinalIgnoreCase))
                        {
                            DrawWaypointBadge(memDc, w, h, item, bx, by, bw);
                        }
                        else if (s_config.Nametags && item.MaxHp > 0f &&
                                 item.Kind.Equals("hostile", StringComparison.OrdinalIgnoreCase))
                        {
                            DrawHostileMiniTag(memDc, w, h, item, bx, by, bw);
                        }
                        else
                        {
                            DrawSimpleLabel(memDc, w, h, item, bx, by);
                        }
                    }
                }

                // 5. Compact Stream-Proof Status HUD pill
                if (s_config.ShowHud)
                {
                    DrawStatusHud(memDc, w, isStale, visibleItems, isStale ? 0 : frame!.Trails.Length);
                }

                SelectObject(memDc, oldBrush);
                if (oldFont != IntPtr.Zero) SelectObject(memDc, oldFont);
            }

            BitBlt(hdc, 0, 0, w, h, memDc, 0, 0, SRCCOPY);
        }
        finally
        {
            EndPaint(hwnd, ref ps);
        }
    }

    private static bool TryReserveLabelRect(in RECT candidate, bool force)
    {
        if (!force)
        {
            for (int i = 0; i < s_placedLabels.Count; i++)
            {
                RECT r = s_placedLabels[i];
                if (candidate.Left < r.Right && candidate.Right > r.Left &&
                    candidate.Top < r.Bottom && candidate.Bottom > r.Top)
                    return false;
            }
        }
        if (s_placedLabels.Count < 128)
            s_placedLabels.Add(candidate);
        return true;
    }

    private static void DrawStatusHud(IntPtr memDc, int w, bool isStale, int itemCount, int trailCount)
    {
        bool vi = EspConfig.NormalizeLanguage(s_config.Language) == EspConfig.LangVi;
        s_labelSb.Clear();
        s_labelSb.Append("ESP ");
        if (isStale)
        {
            s_labelSb.Append(vi ? "CHO" : "IDLE");
        }
        else
        {
            int fps = (int)Math.Round(Volatile.Read(ref s_emaFps));
            s_labelSb.Append(fps > 0 ? $"{fps} FPS" : "LIVE");
            s_labelSb.Append(" | ").Append(itemCount);
            if (trailCount > 0)
                s_labelSb.Append(" +").Append(trailCount).Append('T');
        }
        if (s_config.HitboxExpand > 0.001f)
            s_labelSb.Append(" | HB+").Append(s_config.HitboxExpand.ToString("0.00", CultureInfo.InvariantCulture));
        if (s_config.AutoSwapTool)
            s_labelSb.Append(" | AS");
        if (s_config.AutoShield)
            s_labelSb.Append(" | SHD");
        s_labelSb.Append(" | F9");

        string text = s_labelSb.ToString();
        GetTextExtentPoint32W(memDc, text, text.Length, out SIZE sz);
        const int padX = 8;
        const int padY = 4;
        int pillW = Math.Min(w - 16, sz.cx + padX * 2 + 10);
        int pillH = sz.cy + padY * 2;
        int x = 10;
        int y = 10;

        var bg = new RECT { Left = x, Top = y, Right = x + pillW, Bottom = y + pillH };
        FillRect(memDc, ref bg, s_hudBgBrush);

        IntPtr borderPen = GetCachedPen(1, isStale ? COLOR_HUD_BORDER : DEFAULT_COLOR_REF);
        IntPtr oldPen = SelectObject(memDc, borderPen);
        try
        {
            Rectangle(memDc, x, y, x + pillW, y + pillH);
        }
        finally
        {
            SelectObject(memDc, oldPen);
        }

        // Status indicator dot
        var dot = new RECT { Left = x + 6, Top = y + pillH / 2 - 3, Right = x + 12, Bottom = y + pillH / 2 + 3 };
        FillRect(memDc, ref dot, isStale ? s_hpYellowBrush : s_hpGreenBrush);

        SetTextColor(memDc, isStale ? COLOR_MUTED : COLOR_WHITE);
        TextOutW(memDc, x + 16, y + padY, text, text.Length);
    }

    private static void DrawItemBox(IntPtr memDc, int w, int h, in EspItem item, int bx, int by, int bw, int bh)
    {
        IntPtr pen = GetCachedPen(2, item.ColorRef);
        IntPtr oldPen = SelectObject(memDc, pen);
        try
        {
            if (s_config.Box3d && item.Corners16 is { Length: 16 } p)
            {
                foreach (var (a, b) in CubeEdges)
                {
                    DrawClippedLine(memDc,
                        p[a * 2] * w, p[a * 2 + 1] * h,
                        p[b * 2] * w, p[b * 2 + 1] * h,
                        w, h);
                }
            }
            else if (s_config.Box3d && item.ClippedEdges is { Length: >= 4 } e)
            {
                for (int i = 0; i + 3 < e.Length; i += 4)
                {
                    DrawClippedLine(memDc,
                        e[i] * w, e[i + 1] * h,
                        e[i + 2] * w, e[i + 3] * h,
                        w, h);
                }
            }
            else
            {
                Rectangle(memDc, bx, by, bx + bw, by + bh);
            }
        }
        finally
        {
            SelectObject(memDc, oldPen);
        }
    }

    private static void DrawPlayerNametag(IntPtr memDc, int w, int h, in EspItem item, int bx, int by, int bw)
    {
        string name = string.IsNullOrEmpty(item.Label) ? "Player" : item.Label;
        s_labelSb.Clear();
        s_labelSb.Append(name);
        if (item.Distance > 0 && !HasDistanceSuffix(name))
            s_labelSb.Append(" [").Append(item.Distance).Append("m]");
        if (item.MaxHp > 0f)
            s_labelSb.Append("  ").Append(FormatHp(item.Hp)).Append('/').Append(FormatHp(item.MaxHp));

        string text = s_labelSb.ToString();
        GetTextExtentPoint32W(memDc, text, text.Length, out SIZE textSize);

        bool showHeld = s_config.ShowHeldItem && !string.IsNullOrEmpty(item.HeldItem);
        SIZE heldSize = default;
        if (showHeld)
            GetTextExtentPoint32W(memDc, item.HeldItem, item.HeldItem.Length, out heldSize);

        const int padX = 6;
        const int padY = 3;
        const int heldGap = 1;
        const int barGap = 3;
        const int barHeight = 4;

        bool hasHpBar = item.MaxHp > 0f;
        int maxTextW = showHeld ? Math.Max(textSize.cx, heldSize.cx) : textSize.cx;
        int badgeW = Math.Max(maxTextW + padX * 2, hasHpBar ? 72 : 44);
        int badgeH = padY + textSize.cy
                   + (showHeld ? heldGap + heldSize.cy : 0)
                   + (hasHpBar ? barGap + barHeight + padY : padY);

        int centerX = bx + bw / 2;
        int badgeX = Math.Clamp(centerX - badgeW / 2, 2, Math.Max(2, w - badgeW - 2));
        int badgeY = Math.Clamp(by - badgeH - 5, 2, Math.Max(2, h - badgeH - 2));

        var bgRect = new RECT { Left = badgeX, Top = badgeY, Right = badgeX + badgeW, Bottom = badgeY + badgeH };
        TryReserveLabelRect(bgRect, force: true);
        FillRect(memDc, ref bgRect, s_badgeBgBrush);

        IntPtr borderPen = GetCachedPen(1, item.ColorRef);
        IntPtr oldPen = SelectObject(memDc, borderPen);
        try
        {
            Rectangle(memDc, badgeX, badgeY, badgeX + badgeW, badgeY + badgeH);
        }
        finally
        {
            SelectObject(memDc, oldPen);
        }

        int textX = badgeX + (badgeW - textSize.cx) / 2;
        int textY = badgeY + padY;
        SetTextColor(memDc, COLOR_WHITE);
        TextOutW(memDc, textX, textY, text, text.Length);

        int bottomTextY = textY + textSize.cy;
        if (showHeld)
        {
            int heldX = badgeX + (badgeW - heldSize.cx) / 2;
            int heldY = bottomTextY + heldGap;
            SetTextColor(memDc, COLOR_HELD_CYAN);
            TextOutW(memDc, heldX, heldY, item.HeldItem, item.HeldItem.Length);
            bottomTextY = heldY + heldSize.cy;
        }

        if (hasHpBar)
        {
            DrawHpBar(memDc, badgeX + padX, bottomTextY + barGap, Math.Max(4, badgeW - padX * 2), barHeight, item.Hp, item.MaxHp);
        }
    }

    private static void DrawHostileMiniTag(IntPtr memDc, int w, int h, in EspItem item, int bx, int by, int bw)
    {
        if (string.IsNullOrEmpty(item.Label)) return;

        s_labelSb.Clear();
        s_labelSb.Append(item.Label);
        if (item.Distance > 0 && !HasDistanceSuffix(item.Label))
            s_labelSb.Append(' ').Append(item.Distance).Append('m');
        s_labelSb.Append("  ").Append(FormatHp(item.Hp)).Append('/').Append(FormatHp(item.MaxHp));

        string text = s_labelSb.ToString();
        GetTextExtentPoint32W(memDc, text, text.Length, out SIZE textSize);

        const int padX = 4;
        const int padY = 2;
        const int barGap = 2;
        const int barHeight = 3;
        int badgeW = Math.Max(textSize.cx + padX * 2, 52);
        int badgeH = padY + textSize.cy + barGap + barHeight + padY;

        int centerX = bx + bw / 2;
        int badgeX = Math.Clamp(centerX - badgeW / 2, 2, Math.Max(2, w - badgeW - 2));
        int badgeY = Math.Clamp(by - badgeH - 3, 2, Math.Max(2, h - badgeH - 2));

        var bgRect = new RECT { Left = badgeX, Top = badgeY, Right = badgeX + badgeW, Bottom = badgeY + badgeH };
        if (!TryReserveLabelRect(bgRect, force: false))
            return;

        FillRect(memDc, ref bgRect, s_badgeBgBrush);
        int textX = badgeX + (badgeW - textSize.cx) / 2;
        int textY = badgeY + padY;
        SetTextColor(memDc, item.ColorRef);
        TextOutW(memDc, textX, textY, text, text.Length);

        DrawHpBar(memDc, badgeX + padX, textY + textSize.cy + barGap, Math.Max(4, badgeW - padX * 2), barHeight, item.Hp, item.MaxHp);
    }

    private static void DrawHpBar(IntPtr memDc, int barX, int barY, int barW, int barHeight, float hp, float maxHp)
    {
        var trackRect = new RECT { Left = barX, Top = barY, Right = barX + barW, Bottom = barY + barHeight };
        FillRect(memDc, ref trackRect, s_hpTrackBrush);

        float ratio = Math.Clamp(hp / maxHp, 0f, 1f);
        int fillW = (int)Math.Round(barW * ratio);
        if (fillW > 0)
        {
            IntPtr fillBrush = ratio > 0.60f
                ? s_hpGreenBrush
                : ratio >= 0.30f ? s_hpYellowBrush : s_hpRedBrush;
            var fillRect = new RECT { Left = barX, Top = barY, Right = barX + fillW, Bottom = barY + barHeight };
            FillRect(memDc, ref fillRect, fillBrush);
        }

        // Gold absorption highlight when hp > mhp
        if (hp > maxHp)
        {
            float absRatio = Math.Clamp((hp - maxHp) / maxHp, 0.15f, 1f);
            int absW = Math.Max(4, (int)Math.Round(barW * absRatio));
            var goldRect = new RECT { Left = barX, Top = barY, Right = barX + absW, Bottom = barY + Math.Min(2, barHeight) };
            FillRect(memDc, ref goldRect, s_hpGoldBrush);
        }
    }

    private static void DrawWaypointBadge(IntPtr memDc, int w, int h, in EspItem item, int bx, int by, int bw)
    {
        string name = string.IsNullOrEmpty(item.Label) ? "Cue" : item.Label;
        const string prefix = "\u25C6 ";
        string body = item.Distance > 0 && !HasDistanceSuffix(name)
            ? $"{name} [{item.Distance}m]"
            : name;

        GetTextExtentPoint32W(memDc, prefix, prefix.Length, out SIZE prefixSize);
        GetTextExtentPoint32W(memDc, body, body.Length, out SIZE bodySize);

        const int padX = 6;
        const int padY = 3;
        int contentW = prefixSize.cx + bodySize.cx;
        int contentH = Math.Max(prefixSize.cy, bodySize.cy);
        int badgeW = Math.Max(contentW + padX * 2, 48);
        int badgeH = contentH + padY * 2;

        int centerX = bx + bw / 2;
        int badgeX = Math.Clamp(centerX - badgeW / 2, 2, Math.Max(2, w - badgeW - 2));
        int badgeY = Math.Clamp(by - badgeH - 4, 2, Math.Max(2, h - badgeH - 2));

        var bgRect = new RECT { Left = badgeX, Top = badgeY, Right = badgeX + badgeW, Bottom = badgeY + badgeH };
        TryReserveLabelRect(bgRect, force: true);
        FillRect(memDc, ref bgRect, s_badgeBgBrush);

        IntPtr borderPen = GetCachedPen(1, item.ColorRef);
        IntPtr oldPen = SelectObject(memDc, borderPen);
        try
        {
            Rectangle(memDc, badgeX, badgeY, badgeX + badgeW, badgeY + badgeH);
        }
        finally
        {
            SelectObject(memDc, oldPen);
        }

        int textX = badgeX + (badgeW - contentW) / 2;
        int textY = badgeY + padY;
        SetTextColor(memDc, item.ColorRef);
        TextOutW(memDc, textX, textY, prefix, prefix.Length);
        SetTextColor(memDc, COLOR_WHITE);
        TextOutW(memDc, textX + prefixSize.cx, textY, body, body.Length);
    }

    private static void DrawSimpleLabel(IntPtr memDc, int w, int h, in EspItem item, int bx, int by)
    {
        if (string.IsNullOrEmpty(item.Label)) return;

        // "Hide block names" keeps the wireframe but drops the text badge for block/lava ESP only.
        if (!s_config.BlockLabels &&
            (item.Kind.Equals("block", StringComparison.OrdinalIgnoreCase) ||
             item.Kind.Equals("lava", StringComparison.OrdinalIgnoreCase)))
            return;

        s_labelSb.Clear();
        s_labelSb.Append(item.Label);
        if (item.Distance > 0 && !HasDistanceSuffix(item.Label))
            s_labelSb.Append(' ').Append(item.Distance).Append('m');
        if (item.Hp > 0f && item.MaxHp > 0f)
            s_labelSb.Append(" (").Append(FormatHp(item.Hp)).Append('/').Append(FormatHp(item.MaxHp)).Append(')');

        string label = s_labelSb.ToString();
        GetTextExtentPoint32W(memDc, label, label.Length, out SIZE textSize);
        int tx = Math.Clamp(bx, 2, Math.Max(2, w - textSize.cx - 4));
        int ty = Math.Clamp(by - textSize.cy - 2, 2, Math.Max(2, h - textSize.cy - 2));

        var bounds = new RECT { Left = tx - 2, Top = ty - 1, Right = tx + textSize.cx + 2, Bottom = ty + textSize.cy + 1 };
        if (!TryReserveLabelRect(bounds, force: false))
            return;

        DrawOutlinedText(memDc, tx, ty, label, item.ColorRef);
    }

    private static void DrawTrail(IntPtr memDc, int w, int h, in EspTrail trail)
    {
        IntPtr pen = GetCachedPen(2, trail.ColorRef);
        IntPtr oldPen = SelectObject(memDc, pen);
        try
        {
            float[] pts = trail.Points;
            for (int i = 0; i + 3 < pts.Length; i += 2)
            {
                float x0 = pts[i];
                float y0 = pts[i + 1];
                float x1 = pts[i + 2];
                float y1 = pts[i + 3];

                // Skip out-of-range spikes / behind-camera wraparounds
                if (x0 < -2f || x0 > 3f || y0 < -2f || y0 > 3f ||
                    x1 < -2f || x1 > 3f || y1 < -2f || y1 > 3f ||
                    MathF.Abs(x1 - x0) > 1.5f || MathF.Abs(y1 - y0) > 1.5f)
                    continue;

                DrawClippedLine(memDc, x0 * w, y0 * h, x1 * w, y1 * h, w, h);
            }

            if (trail.HasHit && trail.HitX is >= -0.05f and <= 1.05f && trail.HitY is >= -0.05f and <= 1.05f)
            {
                int hx = Math.Clamp((int)Math.Round(trail.HitX * w), 0, Math.Max(0, w - 1));
                int hy = Math.Clamp((int)Math.Round(trail.HitY * h), 0, Math.Max(0, h - 1));

                // 6px diamond target marker
                const int r = 6;
                MoveToEx(memDc, hx, hy - r, IntPtr.Zero);
                LineTo(memDc, hx + r, hy);
                LineTo(memDc, hx, hy + r);
                LineTo(memDc, hx - r, hy);
                LineTo(memDc, hx, hy - r);

                // Crosshair ticks
                MoveToEx(memDc, hx - r - 4, hy, IntPtr.Zero);
                LineTo(memDc, hx - r + 2, hy);
                MoveToEx(memDc, hx + r - 2, hy, IntPtr.Zero);
                LineTo(memDc, hx + r + 4, hy);
                MoveToEx(memDc, hx, hy - r - 4, IntPtr.Zero);
                LineTo(memDc, hx, hy - r + 2);
                MoveToEx(memDc, hx, hy + r - 2, IntPtr.Zero);
                LineTo(memDc, hx, hy + r + 4);
            }
        }
        finally
        {
            SelectObject(memDc, oldPen);
        }

        if (trail.HasHit && !string.IsNullOrEmpty(trail.HitLabel) &&
            trail.HitX is >= -0.05f and <= 1.05f && trail.HitY is >= -0.05f and <= 1.05f)
        {
            int hx = Math.Clamp((int)Math.Round(trail.HitX * w), 0, Math.Max(0, w - 1));
            int hy = Math.Clamp((int)Math.Round(trail.HitY * h), 0, Math.Max(0, h - 1));
            int lx = Math.Clamp(hx + 10, 2, Math.Max(2, w - 70));
            int ly = Math.Clamp(hy - 18, 2, Math.Max(2, h - 18));
            DrawOutlinedText(memDc, lx, ly, trail.HitLabel, trail.ColorRef);
        }
    }

    private static void DrawOutlinedText(IntPtr memDc, int x, int y, string text, uint colorRef)
    {
        // Crisp 1px black outline (0x000000 != colorkey 0x010101)
        SetTextColor(memDc, 0x00000000);
        TextOutW(memDc, x - 1, y, text, text.Length);
        TextOutW(memDc, x + 1, y, text, text.Length);
        TextOutW(memDc, x, y - 1, text, text.Length);
        TextOutW(memDc, x, y + 1, text, text.Length);

        SetTextColor(memDc, colorRef);
        TextOutW(memDc, x, y, text, text.Length);
    }

    private static void DrawClippedLine(IntPtr memDc, double x0, double y0, double x1, double y1, int w, int h)
    {
        if (!double.IsFinite(x0) || !double.IsFinite(y0) || !double.IsFinite(x1) || !double.IsFinite(y1))
            return;

        // Guard against extreme projections before Liang-Barsky clipping
        double limit = Math.Max(w, h) * 8.0;
        if (Math.Abs(x0) > limit && Math.Abs(x1) > limit) return;
        if (Math.Abs(y0) > limit && Math.Abs(y1) > limit) return;

        if (!ClipSegment(ref x0, ref y0, ref x1, ref y1, -2.0, -2.0, w + 2.0, h + 2.0))
            return;

        MoveToEx(memDc, (int)Math.Round(x0), (int)Math.Round(y0), IntPtr.Zero);
        LineTo(memDc, (int)Math.Round(x1), (int)Math.Round(y1));
    }

    private static bool ClipSegment(ref double x0, ref double y0, ref double x1, ref double y1,
        double minX, double minY, double maxX, double maxY)
    {
        double dx = x1 - x0;
        double dy = y1 - y0;
        double t0 = 0.0, t1 = 1.0;

        static bool ClipTest(double p, double q, ref double t0, ref double t1)
        {
            if (Math.Abs(p) < 1e-12) return q >= 0.0;
            double r = q / p;
            if (p < 0.0)
            {
                if (r > t1) return false;
                if (r > t0) t0 = r;
            }
            else
            {
                if (r < t0) return false;
                if (r < t1) t1 = r;
            }
            return true;
        }

        if (!ClipTest(-dx, x0 - minX, ref t0, ref t1)) return false;
        if (!ClipTest(dx, maxX - x0, ref t0, ref t1)) return false;
        if (!ClipTest(-dy, y0 - minY, ref t0, ref t1)) return false;
        if (!ClipTest(dy, maxY - y0, ref t0, ref t1)) return false;

        double nx0 = x0 + t0 * dx;
        double ny0 = y0 + t0 * dy;
        double nx1 = x0 + t1 * dx;
        double ny1 = y0 + t1 * dy;
        x0 = nx0; y0 = ny0; x1 = nx1; y1 = ny1;
        return true;
    }

    internal static bool HasDistanceSuffix(string s) =>
        s.Length >= 2 && (s[^1] is 'm' or 'M') && char.IsDigit(s[^2]);

    private static string FormatHp(float value) =>
        value.ToString("0.#", CultureInfo.InvariantCulture);

    private static CheckBox? FindCheckBox(Control root, string text)
    {
        foreach (Control child in root.Controls)
        {
            if (child is CheckBox chk && chk.Text == text)
                return chk;
            CheckBox? nested = FindCheckBox(child, text);
            if (nested is not null)
                return nested;
        }
        return null;
    }

    private static Button? FindButton(Control root, string text)
    {
        foreach (Control child in root.Controls)
        {
            if (child is Button btn && btn.Text == text)
                return btn;
            Button? nested = FindButton(child, text);
            if (nested is not null)
                return nested;
        }
        return null;
    }

    private static NumericUpDown? FindHitboxNumeric(Control root)
    {
        foreach (Control child in root.Controls)
        {
            if (child is NumericUpDown nud && nud.DecimalPlaces == 2)
                return nud;
            NumericUpDown? nested = FindHitboxNumeric(child);
            if (nested is not null)
                return nested;
        }
        return null;
    }

    private static NumericUpDown? FindMaxDistNumeric(Control root)
    {
        foreach (Control child in root.Controls)
        {
            if (child is NumericUpDown nud && nud.Maximum == EspConfig.MaxMaxEspDistance)
                return nud;
            NumericUpDown? nested = FindMaxDistNumeric(child);
            if (nested is not null)
                return nested;
        }
        return null;
    }

    private static TextBox? FindTextBoxByPlaceholder(Control root, string placeholderSubstr)
    {
        foreach (Control child in root.Controls)
        {
            if (child is TextBox tb && tb.PlaceholderText.Contains(placeholderSubstr, StringComparison.OrdinalIgnoreCase))
                return tb;
            TextBox? nested = FindTextBoxByPlaceholder(child, placeholderSubstr);
            if (nested is not null)
                return nested;
        }
        return null;
    }

    private static int RunSelfTest()
    {
        int passed = 0;
        int failed = 0;
        ResetSeqTracker();

        void Assert(bool cond, string name)
        {
            if (cond) { Console.WriteLine($"[PASS] {name}"); passed++; }
            else { Console.Error.WriteLine($"[FAIL] {name}"); failed++; }
        }

        // 1. Valid v1 JSON packet (backward compatibility)
        var validV1 = """{"pid":12345,"ts":1732700000000,"items":[{"x":0.42,"y":0.35,"w":0.08,"h":0.16,"c":"#00FF88","l":"Steve 12m","k":"player"}]}"""u8;
        var frameV1 = ParsePacket(validV1, 100);
        Assert(frameV1 is not null && frameV1.Pid == 12345 && frameV1.Ts == 1732700000000 && frameV1.Items.Length == 1 && frameV1.Trails.Length == 0, "Parse valid v1 packet metadata");
        Assert(frameV1 is not null && Math.Abs(frameV1.Items[0].X - 0.42) < 1e-6 && frameV1.Items[0].Label == "Steve 12m" && frameV1.Items[0].Kind == "player" && frameV1.Items[0].HeldItem == "", "Parse valid v1 item fields (default empty HeldItem)");
        Assert(frameV1 is not null && frameV1.Items[0].ColorRef == 0x0088FF00, "Parse valid item color (#00FF88 -> BGR)");

        // 2. Valid v2.2/v2.3 JSON packet (p 16 floats, e clipped edges, hp/mhp/d, it held item, waypoint kind, trails)
        var validV22 = """
        {
          "pid": 54321,
          "ts": 1732700001234,
          "items": [
            {
              "x": 0.40, "y": 0.30, "w": 0.10, "h": 0.20,
              "c": "#00FF88", "l": "Steve", "k": "player",
              "d": 12, "hp": 18.5, "mhp": 20.0,
              "it": "Mace | Totem",
              "p": [0.40,0.50, 0.50,0.50, 0.40,0.30, 0.50,0.30, 0.42,0.48, 0.52,0.48, 0.42,0.28, 0.52,0.28]
            },
            {
              "x": 0.10, "y": 0.40, "w": 0.08, "h": 0.14,
              "c": "#FF4444", "l": "Zombie", "k": "hostile",
              "d": 9, "hp": 12.0, "mhp": 20.0,
              "e": [0.10,0.40, 0.18,0.40, 0.18,0.40, 0.18,0.54]
            },
            {
              "x": 0.62, "y": 0.24, "w": 0.06, "h": 0.14,
              "c": "#FF66FF", "l": "Scene 1 Cue", "k": "waypoint",
              "d": 38,
              "it": "01234567890123456789012345678901234567890123456789_OVERFLOW",
              "p": [0.62,0.38, 0.68,0.38, 0.62,0.24, 0.68,0.24, 0.63,0.37, 0.69,0.37, 0.63,0.23, 0.69,0.23]
            }
          ],
          "trails": [
            {
              "c": "#00FFFF",
              "pts": [0.50,0.52, 0.53,0.47, 0.55,0.44],
              "hit": [0.55, 0.44],
              "hl": "Pearl 24m"
            }
          ]
        }
        """u8;
        var frameV2 = ParsePacket(validV22, 200);
        Assert(frameV2 is not null && frameV2.Items.Length == 3 && frameV2.Trails.Length == 1, "Parse valid v2.2 packet counts");
        Assert(frameV2 is not null &&
               frameV2.Items[0].Distance == 12 &&
               Math.Abs(frameV2.Items[0].Hp - 18.5f) < 1e-4 &&
               Math.Abs(frameV2.Items[0].MaxHp - 20.0f) < 1e-4 &&
               frameV2.Items[0].HeldItem == "Mace | Totem" &&
               frameV2.Items[0].Corners16 is { Length: 16 } corners &&
               Math.Abs(corners[15] - 0.28f) < 1e-4, "Parse v2.2 player hp/mhp/d + it + p[16]");
        Assert(frameV2 is not null &&
               frameV2.Items[1].Corners16 is null &&
               frameV2.Items[1].ClippedEdges is { Length: 8 } &&
               frameV2.Items[1].Distance == 9, "Parse v2.2 item clipped edges e[4*k]");
        Assert(frameV2 is not null &&
               frameV2.Items[2].Kind == "waypoint" &&
               frameV2.Items[2].Label == "Scene 1 Cue" &&
               frameV2.Items[2].Distance == 38 &&
               frameV2.Items[2].ColorRef == 0x00FF66FF &&
               frameV2.Items[2].HeldItem.Length == 48, "Parse v2.2 waypoint item + truncate 'it' to 48 chars");
        Assert(frameV2 is not null &&
               frameV2.Trails[0].Points.Length == 6 &&
               frameV2.Trails[0].HasHit &&
               Math.Abs(frameV2.Trails[0].HitX - 0.55f) < 1e-4 &&
               Math.Abs(frameV2.Trails[0].HitY - 0.44f) < 1e-4 &&
               frameV2.Trails[0].HitLabel == "Pearl 24m" &&
               frameV2.Trails[0].ColorRef == 0x00FFFF00, "Parse v2.2 trail pts + hit + hl + color");

        var prevCfg = s_config;
        s_config = new EspConfig { ShowPlayers = false, ShowHostiles = false, ShowPassives = false, ShowItems = false, ShowStorage = false, BlockEsp = false, LavaEsp = false };
        Assert(ShouldRenderKind("waypoint") && !ShouldRenderKind("player"), "Waypoint kind renders regardless of entity/block toggles");
        s_config = prevCfg;

        // 3. Malformed packets rejected safely
        Assert(ParsePacket("not json"u8, 1) is null, "Reject malformed JSON");
        Assert(ParsePacket("[]"u8, 1) is null, "Reject non-object JSON");
        Assert(ParsePacket("""{"pid":1}"""u8, 1) is null, "Reject missing items array");
        Assert(ParsePacket(ReadOnlySpan<byte>.Empty, 1) is null, "Reject empty payload");

        // 3b. Protocol version + monotonic sequence guards + PID restart reset
        Assert(ParsePacket("""{"pid":100,"ts":2,"v":2,"seq":10,"items":[]}"""u8, 1) is not null, "Accept frame with supported protocol version and increasing seq");
        Assert(ParsePacket("""{"pid":100,"ts":3,"v":2,"seq":10,"items":[]}"""u8, 2) is null, "Reject replayed/duplicate seq");
        Assert(ParsePacket("""{"pid":100,"ts":4,"v":2,"seq":9,"items":[]}"""u8, 3) is null, "Reject out-of-order seq");
        Assert(ParsePacket("""{"pid":100,"ts":5,"v":2,"seq":11,"items":[]}"""u8, 4) is not null, "Accept newer seq after duplicate");
        Assert(ParsePacket("""{"pid":100,"ts":6,"v":99,"seq":12,"items":[]}"""u8, 5) is null, "Reject unsupported protocol version");
        Assert(ParsePacket("""{"pid":200,"ts":7,"v":2,"seq":1,"items":[]}"""u8, 6) is not null, "Reset seq tracker cleanly when Minecraft restarts with new PID");
        Assert(ParsePacket("""{"pid":200,"ts":8,"v":2,"seq":1,"items":[]}"""u8, 7) is null, "Reject duplicate seq on new PID");

        // 4. Coordinate clamping & invalid item dropping
        var clampJson = """{"pid":1,"ts":2,"items":[{"x":-0.1,"y":0.9,"w":0.3,"h":0.5,"c":"#FF0000","l":"Edge","k":"hostile"},{"x":2.0,"y":2.0,"w":0.1,"h":0.1,"c":"#FFFFFF","l":"Offscreen","k":"mob"},{"x":0.1,"y":0.1,"w":-0.2,"h":0.1,"c":"#FFFFFF","l":"NegW","k":"mob"}]}"""u8;
        var clamped = ParsePacket(clampJson, 200);
        Assert(clamped is not null && clamped.Items.Length == 1, "Drop offscreen & negative-size items");
        Assert(clamped is not null && Math.Abs(clamped.Items[0].X - 0.0) < 1e-6 && Math.Abs(clamped.Items[0].W - 0.2) < 1e-6 &&
               Math.Abs(clamped.Items[0].Y - 0.9) < 1e-6 && Math.Abs(clamped.Items[0].H - 0.1) < 1e-6, "Clamp coordinates to [0.0..1.0]");

        // 4b. Depth-sorted draw order (back-to-front: lava -> block -> hostile -> player -> waypoint; far -> near)
        var depthItems = new[]
        {
            new EspItem(0.1, 0.1, 0.1, 0.1, DEFAULT_COLOR_REF, "NearPlayer", "player", 5, 20, 20, null, null),
            new EspItem(0.2, 0.2, 0.1, 0.1, DEFAULT_COLOR_REF, "FarPlayer", "player", 40, 20, 20, null, null),
            new EspItem(0.3, 0.3, 0.1, 0.1, DEFAULT_COLOR_REF, "Lava", "lava", 3, 0, 0, null, null),
            new EspItem(0.4, 0.4, 0.1, 0.1, DEFAULT_COLOR_REF, "Cue", "waypoint", 100, 0, 0, null, null),
        };
        s_config = new EspConfig { LavaEsp = true, ShowPlayers = true };
        int drawN = BuildSortedDrawOrder(depthItems);
        Assert(drawN == 4 &&
               depthItems[s_drawOrder[0]].Kind == "lava" &&
               depthItems[s_drawOrder[1]].Label == "FarPlayer" &&
               depthItems[s_drawOrder[2]].Label == "NearPlayer" &&
               depthItems[s_drawOrder[3]].Kind == "waypoint",
            "Depth-sorted draw order renders lava first, then far-to-near players, then waypoints on top");
        s_config = prevCfg;

        // 5. Hex color parser + colorkey collision avoidance + distance suffix guard
        Assert(ParseHexColorRef("#FF0000") == 0x000000FF, "Hex #FF0000 -> BGR 0x000000FF");
        Assert(ParseHexColorRef("#0000FF") == 0x00FF0000, "Hex #0000FF -> BGR 0x00FF0000");
        Assert(ParseHexColorRef("#010101") != COLORKEY_RGB, "Avoid colorkey RGB(1,1,1) collision");
        Assert(ParseHexColorRef("invalid") == DEFAULT_COLOR_REF, "Fallback on invalid hex color");
        Assert(!HasDistanceSuffix("Dream") && !HasDistanceSuffix("Iron Golem") && HasDistanceSuffix("Steve 12m"), "Distance suffix guard ignores names ending in 'm'");

        // 6. EspConfig v2.3 JSON round-trip (all 25 exact camelCase keys) & atomic file persistence
        string tmpCfgPath = Path.Combine(Path.GetTempPath(), $"external-esp-selftest-{Guid.NewGuid():N}.json");
        try
        {
            var cfg = new EspConfig
            {
                EspEnabled = false,
                Box3d = true,
                ShowPlayers = true,
                ShowHostiles = false,
                ShowPassives = true,
                ShowItems = false,
                EntityFilter = "zombie,villager",
                Nametags = true,
                ShowStorage = false,
                BlockEsp = true,
                BlockIds = "diamond_ore,ancient_debris",
                BlockRadius = 64,
                Trajectories = false,
                AutoSwapTool = true,
                AutoShield = true,
                BlockLabels = false,
                LavaEsp = true,
                HitboxExpand = 0.35f,
                HitboxPlayersOnly = false,
                Tracers = true,
                ShowHeldItem = false,
                Waypoints = "Scene1:100,64,-200;BossGate:0,70,0:#FF55FF",
                MaxEspDistance = 256,
                ShowHud = false,
                TracerOrigin = EspConfig.TracerCenter,
                Language = EspConfig.LangEn
            };
            bool saved = cfg.SaveAtomic(tmpCfgPath);
            string rawJson = File.Exists(tmpCfgPath) ? File.ReadAllText(tmpCfgPath) : "";
            var reloaded = EspConfig.LoadOrCreate(tmpCfgPath);

            string[] expected26Keys =
            [
                "espEnabled", "box3d", "showPlayers", "showHostiles", "showPassives", "showItems",
                "entityFilter", "nametags", "showStorage", "blockEsp", "blockIds", "blockRadius",
                "trajectories", "autoSwapTool", "autoShield", "blockLabels", "lavaEsp", "hitboxExpand",
                "hitboxPlayersOnly", "tracers", "showHeldItem", "waypoints",
                "maxEspDistance", "showHud", "tracerOrigin", "language"
            ];
            using var cfgDoc = JsonDocument.Parse(rawJson);
            var actualKeys = cfgDoc.RootElement.EnumerateObject().Select(p => p.Name).ToHashSet(StringComparer.Ordinal);
            Assert(saved && actualKeys.Count == 26 && expected26Keys.All(actualKeys.Contains),
                "EspConfig v2.3 serializes all 26 exact camelCase keys");

            Assert(reloaded.EspEnabled == false &&
                   reloaded.Box3d == true &&
                   reloaded.ShowPlayers == true &&
                   reloaded.ShowHostiles == false &&
                   reloaded.ShowPassives == true &&
                   reloaded.ShowItems == false &&
                   reloaded.EntityFilter == "zombie,villager" &&
                   reloaded.Nametags == true &&
                   reloaded.ShowStorage == false &&
                   reloaded.BlockEsp == true &&
                   reloaded.BlockIds == "diamond_ore,ancient_debris" &&
                   reloaded.BlockRadius == 64 &&
                   reloaded.Trajectories == false &&
                   reloaded.AutoSwapTool == true &&
                   reloaded.AutoShield == true &&
                   reloaded.BlockLabels == false &&
                   reloaded.LavaEsp == true &&
                   Math.Abs(reloaded.HitboxExpand - 0.35f) < 1e-4 &&
                   reloaded.HitboxPlayersOnly == false &&
                   reloaded.Tracers == true &&
                   reloaded.ShowHeldItem == false &&
                   reloaded.Waypoints == "Scene1:100,64,-200;BossGate:0,70,0:#FF55FF" &&
                   reloaded.MaxEspDistance == 256 &&
                   reloaded.ShowHud == false &&
                   reloaded.TracerOrigin == EspConfig.TracerCenter &&
                   reloaded.Language == EspConfig.LangEn,
                "EspConfig v2.3 25-key JSON round-trip fidelity");

            var clampedCfg = new EspConfig { HitboxExpand = 9.5f, Waypoints = null!, MaxEspDistance = 9999, TracerOrigin = "weird", Language = "fr" };
            clampedCfg.Normalize();
            Assert(Math.Abs(clampedCfg.HitboxExpand - EspConfig.MaxHitboxExpand) < 1e-4 &&
                   clampedCfg.Waypoints == "" &&
                   clampedCfg.MaxEspDistance == EspConfig.MaxMaxEspDistance &&
                   clampedCfg.TracerOrigin == EspConfig.TracerBottom &&
                   clampedCfg.Language == EspConfig.LangVi,
                "Normalize clamps HitboxExpand/MaxEspDistance, clears null Waypoints, and normalizes TracerOrigin/Language");
        }
        finally
        {
            try { if (File.Exists(tmpCfgPath)) File.Delete(tmpCfgPath); } catch { }
            try { if (File.Exists(tmpCfgPath + ".tmp")) File.Delete(tmpCfgPath + ".tmp"); } catch { }
        }

        // 7. GDI Pen cache & Backbuffer reuse check
        InitGdiResources();
        try
        {
            IntPtr p1 = GetCachedPen(2, 0x0088FF00);
            IntPtr p2 = GetCachedPen(2, 0x0088FF00);
            IntPtr p3 = GetCachedPen(1, 0x0088FF00);
            Assert(p1 != IntPtr.Zero && p1 == p2 && p1 != p3, "GDI pen cache reuses identical (width, colorRef) HPENs");

            for (uint c = 1; c <= 135; c++)
                _ = GetCachedPen(1, c);
            Assert(s_penCache.Count <= MAX_PEN_CACHE, "GDI pen cache evicts cleanly above 128 entries");
        }
        finally
        {
            DisposeGdiResources();
        }

        // 8. Live WDA_EXCLUDEFROMCAPTURE check on BOTH overlay window AND SettingsForm
        IntPtr testHwnd = CreateOverlayWindow(out int err);
        Assert(testHwnd != IntPtr.Zero, $"Create hidden test overlay window (err={err})");
        if (testHwnd != IntPtr.Zero)
        {
            bool layerOk = SetLayeredWindowAttributes(testHwnd, COLORKEY_RGB, 255, LWA_COLORKEY);
            int layerErr = layerOk ? 0 : Marshal.GetLastWin32Error();
            Assert(layerOk, $"Overlay SetLayeredWindowAttributes(LWA_COLORKEY) succeeded (err={layerErr})");

            bool affinityOk = SetWindowDisplayAffinity(testHwnd, WDA_EXCLUDEFROMCAPTURE);
            int affinityErr = affinityOk ? 0 : Marshal.GetLastWin32Error();
            Assert(affinityOk, $"Overlay SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE) succeeded (err={affinityErr})");
            Assert(GetWindowDisplayAffinity(testHwnd, out uint readAffinity) && readAffinity == WDA_EXCLUDEFROMCAPTURE,
                "GetWindowDisplayAffinity reads back WDA_EXCLUDEFROMCAPTURE");
            bool cleared = SetWindowDisplayAffinity(testHwnd, WDA_NONE);
            Assert(cleared && GetWindowDisplayAffinity(testHwnd, out uint clearedAffinity) && clearedAffinity != WDA_EXCLUDEFROMCAPTURE,
                "Affinity loss after DWM restart is detectable");
            Assert(EnsureOverlayStreamProof(testHwnd), "Lost affinity is restored and re-verified on the next tick");
            DestroyWindow(testHwnd);
        }

        using (var testMenu = new SettingsForm(new EspConfig(), () => { }))
        {
            bool menuAffinityOk = testMenu.EnsureStreamProof(out int menuErr);
            Assert(menuAffinityOk, $"SettingsForm SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE) succeeded (err={menuErr})");
            Assert(testMenu.VerifyStillStreamProof(), "Director Menu re-verifies WDA_EXCLUDEFROMCAPTURE on demand");
        }

        // 9. Director Menu v2.3 controls & EN/VI localization toggle
        var syncCfg = new EspConfig
        {
            BlockIds = "",
            HitboxExpand = 0f,
            LavaEsp = false,
            Tracers = false,
            ShowHeldItem = true,
            ShowHud = true,
            MaxEspDistance = 128,
            TracerOrigin = EspConfig.TracerBottom,
            Waypoints = "",
            Language = EspConfig.LangEn
        };
        using (var menu = new SettingsForm(syncCfg, () => { }))
        {
            menu.CreateControl();
            CheckBox? diamond = FindCheckBox(menu, "Diamond");
            CheckBox? lava = FindCheckBox(menu, "Lava ESP");
            CheckBox? hitbox = FindCheckBox(menu, "Expand hitbox");
            CheckBox? blockLabels = FindCheckBox(menu, "Show block names");
            CheckBox? tracers = FindCheckBox(menu, "Tracers (Snaplines to Players/Cues/Chests)");
            CheckBox? heldItem = FindCheckBox(menu, "Show Player Held Item");
            CheckBox? showHud = FindCheckBox(menu, "Show Status HUD (FPS / Stream-Proof)");
            CheckBox? autoShield = FindCheckBox(menu, "Auto Shield (Block Threats)");
            Button? tracerBottom = FindButton(menu, "Bottom");
            Button? tracerCenter = FindButton(menu, "Center");
            NumericUpDown? maxDistNum = FindMaxDistNumeric(menu);
            TextBox? waypointsBox = FindTextBoxByPlaceholder(menu, "Scene1:100,64,-200");
            Button? sampleBtn = FindButton(menu, "+Sample");
            Button? clearBtn = FindButton(menu, "Clear");
            Button? langEnBtn = FindButton(menu, "EN");
            Button? langViBtn = FindButton(menu, "VI");

            Assert(diamond is not null && lava is not null && hitbox is not null && blockLabels is not null &&
                   tracers is not null && heldItem is not null && showHud is not null && autoShield is not null &&
                   tracerBottom is not null && tracerCenter is not null && maxDistNum is not null &&
                   waypointsBox is not null && sampleBtn is not null && clearBtn is not null &&
                   langEnBtn is not null && langViBtn is not null,
                "Director Menu v2.3 exposes all render, HUD, auto-shield, tracer origin, distance, block, hitbox, waypoint, and EN/VI controls");

            if (diamond is not null)
            {
                diamond.Checked = true;
                Assert(syncCfg.BlockIds.Contains("diamond_ore", StringComparison.Ordinal) &&
                       syncCfg.BlockIds.Contains("deepslate_diamond_ore", StringComparison.Ordinal),
                    "Ticking Diamond adds both ore ids to the CSV");
                diamond.Checked = false;
                Assert(!syncCfg.BlockIds.Contains("diamond_ore", StringComparison.Ordinal),
                    "Unticking Diamond removes the ore ids again");
            }

            if (lava is not null)
            {
                lava.Checked = true;
                Assert(syncCfg.LavaEsp, "Lava ESP toggle reaches the config");
            }

            if (blockLabels is not null)
            {
                blockLabels.Checked = false;
                Assert(!syncCfg.BlockLabels, "Hide block names toggle reaches the config");
            }

            if (showHud is not null && maxDistNum is not null && autoShield is not null)
            {
                showHud.Checked = false;
                autoShield.Checked = true;
                maxDistNum.Value = 256;
                menu.SetTracerOrigin(EspConfig.TracerCenter);
                Assert(!syncCfg.ShowHud && syncCfg.AutoShield && syncCfg.MaxEspDistance == 256 && syncCfg.TracerOrigin == EspConfig.TracerCenter,
                    "Status HUD, Auto Shield, Max ESP Distance, and Tracer Origin controls update config");
            }

            if (hitbox is not null)
            {
                hitbox.Checked = true;
                Assert(syncCfg.HitboxExpand > 0f && syncCfg.HitboxExpand <= EspConfig.MaxHitboxExpand,
                    "Hitbox toggle seeds a non-zero expansion");
                Assert(menu.TryApplyHitboxText("0.75") && Math.Abs(syncCfg.HitboxExpand - 0.75f) < 1e-4f,
                    "Live hitbox text edit accepts dot decimal immediately");
                Assert(menu.TryApplyHitboxText("0,85") && Math.Abs(syncCfg.HitboxExpand - 0.85f) < 1e-4f,
                    "Live hitbox text edit accepts comma decimal immediately");
                NumericUpDown? hitboxNum = FindHitboxNumeric(menu);
                Assert(hitboxNum is not null, "Director Menu exposes 2-decimal hitbox NumericUpDown");
                if (hitboxNum is not null)
                {
                    var prevCulture = Thread.CurrentThread.CurrentCulture;
                    Thread.CurrentThread.CurrentCulture = CultureInfo.GetCultureInfo("en-US");
                    try
                    {
                        hitboxNum.Text = "0,65";
                        menu.CommitPendingHitboxText();
                        Assert(Math.Abs((float)hitboxNum.Value - 0.65f) < 1e-4f && Math.Abs(syncCfg.HitboxExpand - 0.65f) < 1e-4f,
                            "Pending comma hitbox value commits cleanly without reverting");
                    }
                    finally
                    {
                        Thread.CurrentThread.CurrentCulture = prevCulture;
                    }
                }
                hitbox.Checked = false;
                Assert(Math.Abs(syncCfg.HitboxExpand) < 1e-4f, "Hitbox toggle off resets expansion to 0");
            }

            if (tracers is not null && heldItem is not null)
            {
                tracers.Checked = true;
                heldItem.Checked = false;
                Assert(syncCfg.Tracers && !syncCfg.ShowHeldItem, "Tracers & Show Player Held Item toggles reach the config");
            }

            if (waypointsBox is not null && sampleBtn is not null && clearBtn is not null)
            {
                menu.AddSampleWaypoint();
                Assert(syncCfg.Waypoints == "Cue1:0,70,0:#FF66FF" && waypointsBox.Text == "Cue1:0,70,0:#FF66FF",
                    "+Sample populates Cue1:0,70,0:#FF66FF into textbox & config");
                menu.AddSampleWaypoint();
                Assert(syncCfg.Waypoints == "Cue1:0,70,0:#FF66FF", "+Sample does not duplicate existing Cue1");
                waypointsBox.Text = "Scene1:100,64,-200;Cue1:0,70,0:#FF66FF";
                Assert(syncCfg.Waypoints == "Scene1:100,64,-200;Cue1:0,70,0:#FF66FF", "Manual waypoints textbox edit updates config");
                menu.ClearWaypoints();
                Assert(syncCfg.Waypoints == "" && waypointsBox.Text == "", "Clear resets waypoints textbox & config");
            }

            // Switch EN -> VI -> EN and verify localized labels update cleanly
            menu.SetLanguage(EspConfig.LangVi);
            Assert(syncCfg.Language == EspConfig.LangVi &&
                   FindCheckBox(menu, "Bật ESP (F8)") is not null &&
                   FindCheckBox(menu, "Mở rộng hitbox") is not null &&
                   FindCheckBox(menu, "Kim cương (Diamond)") is not null &&
                   FindCheckBox(menu, "Hiện thanh trạng thái (FPS / Ẩn stream)") is not null &&
                   FindCheckBox(menu, "Tự động giơ khiên (Auto Shield)") is not null &&
                   FindButton(menu, "Đáy") is not null &&
                   FindButton(menu, "Tâm") is not null &&
                   FindButton(menu, "+Mẫu") is not null &&
                   FindButton(menu, "Xóa") is not null,
                "Switching language to VI localizes all v2.3 menu controls and updates config");

            menu.SetLanguage(EspConfig.LangEn);
            Assert(syncCfg.Language == EspConfig.LangEn &&
                   FindCheckBox(menu, "ESP Enabled (F8)") is not null &&
                   FindCheckBox(menu, "Expand hitbox") is not null &&
                   FindButton(menu, "Bottom") is not null &&
                   FindButton(menu, "+Sample") is not null,
                "Switching language back to EN restores English menu controls");
        }

        Console.WriteLine(failed == 0 ? $"[SELF-TEST] ALL {passed} PASSED" : $"[SELF-TEST] {failed} FAILED ({passed} passed)");
        return failed == 0 ? 0 : 1;
    }

    // --- Win32 P/Invoke ---
    private delegate IntPtr WndProcDelegate(IntPtr hwnd, uint msg, IntPtr wParam, IntPtr lParam);
    private delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct WNDCLASSEXW
    {
        public uint cbSize, style;
        public IntPtr lpfnWndProc;
        public int cbClsExtra, cbWndExtra;
        public IntPtr hInstance, hIcon, hCursor, hbrBackground;
        public string? lpszMenuName, lpszClassName;
        public IntPtr hIconSm;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X, Y; }

    [StructLayout(LayoutKind.Sequential)]
    private struct SIZE { public int cx, cy; }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct PAINTSTRUCT
    {
        public IntPtr hdc;
        public bool fErase;
        public RECT rcPaint;
        public bool fRestore, fIncUpdate;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 32)]
        public byte[] rgbReserved;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr GetModuleHandleW(string? lpModuleName);

    [DllImport("user32.dll")]
    private static extern bool SetProcessDpiAwarenessContext(IntPtr value);

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hwnd);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern ushort RegisterClassExW(ref WNDCLASSEXW lpwcx);

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateWindowExW(uint dwExStyle, string lpClassName, string lpWindowName, uint dwStyle,
        int x, int y, int nWidth, int nHeight, IntPtr hWndParent, IntPtr hMenu, IntPtr hInstance, IntPtr lpParam);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetWindowDisplayAffinity(IntPtr hWnd, uint dwAffinity);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetWindowDisplayAffinity(IntPtr hWnd, out uint dwAffinity);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetLayeredWindowAttributes(IntPtr hwnd, uint crKey, byte bAlpha, uint dwFlags);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

    [DllImport("user32.dll")]
    private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

    [DllImport("user32.dll")]
    private static extern IntPtr SetTimer(IntPtr hWnd, int nIDEvent, uint uElapse, IntPtr lpTimerFunc);

    [DllImport("user32.dll")]
    private static extern bool KillTimer(IntPtr hWnd, int uIDEvent);

    [DllImport("user32.dll")]
    private static extern IntPtr DefWindowProcW(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern bool PostMessageW(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern bool DestroyWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    private static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int X, int Y, int cx, int cy, uint uFlags);

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern IntPtr GetAncestor(IntPtr hwnd, uint gaFlags);

    [DllImport("user32.dll")]
    private static extern bool InvalidateRect(IntPtr hWnd, IntPtr lpRect, bool bErase);

    [DllImport("user32.dll")]
    private static extern bool UpdateWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern IntPtr BeginPaint(IntPtr hWnd, out PAINTSTRUCT lpPaint);

    [DllImport("user32.dll")]
    private static extern bool EndPaint(IntPtr hWnd, ref PAINTSTRUCT lpPaint);

    [DllImport("user32.dll")]
    private static extern int FillRect(IntPtr hDC, ref RECT lprc, IntPtr hbr);

    [DllImport("user32.dll")]
    private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

    [DllImport("user32.dll")]
    private static extern bool IsWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern bool IsIconic(IntPtr hWnd);

    [DllImport("user32.dll")]
    private static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    private static extern bool GetClientRect(IntPtr hWnd, out RECT lpRect);

    [DllImport("user32.dll")]
    private static extern bool ClientToScreen(IntPtr hWnd, ref POINT lpPoint);

    [DllImport("user32.dll")]
    private static extern int GetWindowLongW(IntPtr hWnd, int nIndex);

    [DllImport("user32.dll")]
    private static extern int GetWindowTextLengthW(IntPtr hWnd);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowTextW(IntPtr hWnd, StringBuilder lpString, int nMaxCount);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreateCompatibleDC(IntPtr hdc);

    [DllImport("gdi32.dll")]
    private static extern bool DeleteDC(IntPtr hdc);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreateCompatibleBitmap(IntPtr hdc, int cx, int cy);

    [DllImport("gdi32.dll")]
    private static extern IntPtr SelectObject(IntPtr hdc, IntPtr h);

    [DllImport("gdi32.dll")]
    private static extern bool DeleteObject(IntPtr ho);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreateSolidBrush(uint color);

    [DllImport("gdi32.dll")]
    private static extern IntPtr CreatePen(int iStyle, int cWidth, uint color);

    [DllImport("gdi32.dll")]
    private static extern IntPtr GetStockObject(int i);

    [DllImport("gdi32.dll")]
    private static extern bool Rectangle(IntPtr hdc, int left, int top, int right, int bottom);

    [DllImport("gdi32.dll")]
    private static extern bool MoveToEx(IntPtr hdc, int x, int y, IntPtr lppt);

    [DllImport("gdi32.dll")]
    private static extern bool LineTo(IntPtr hdc, int x, int y);

    [DllImport("gdi32.dll")]
    private static extern int SetBkMode(IntPtr hdc, int mode);

    [DllImport("gdi32.dll")]
    private static extern uint SetTextColor(IntPtr hdc, uint color);

    [DllImport("gdi32.dll", CharSet = CharSet.Unicode)]
    private static extern bool TextOutW(IntPtr hdc, int x, int y, string lpString, int c);

    [DllImport("gdi32.dll", CharSet = CharSet.Unicode)]
    private static extern bool GetTextExtentPoint32W(IntPtr hdc, string lpString, int c, out SIZE psizl);

    [DllImport("gdi32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr CreateFontW(int cHeight, int cWidth, int cEscapement, int cOrientation, int cWeight,
        uint bItalic, uint bUnderline, uint bStrikeOut, uint iCharSet, uint iOutPrecision, uint iClipPrecision,
        uint iQuality, uint iPitchAndFamily, string pszFaceName);

    [DllImport("gdi32.dll")]
    private static extern bool BitBlt(IntPtr hdc, int x, int y, int cx, int cy, IntPtr hdcSrc, int x1, int y1, int rop);
}
