using System.Drawing;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace ExternalEspOverlay;

internal sealed class SettingsForm : Form
{
    private const uint WDA_EXCLUDEFROMCAPTURE = 0x00000011;

    private static readonly Color BgDark = Color.FromArgb(20, 20, 28);
    private static readonly Color SurfaceDark = Color.FromArgb(30, 31, 44);
    private static readonly Color InputBg = Color.FromArgb(15, 16, 23);
    private static readonly Color ActivePillBg = Color.FromArgb(24, 52, 74);
    private static readonly Color BorderSubtle = Color.FromArgb(58, 62, 84);
    private static readonly Color TextPrimary = Color.FromArgb(232, 234, 246);
    private static readonly Color TextMuted = Color.FromArgb(148, 156, 180);
    private static readonly Color AccentGreen = Color.FromArgb(0, 255, 136);
    private static readonly Color AccentCyan = Color.FromArgb(56, 189, 248);
    private static readonly Color AccentOrange = Color.FromArgb(255, 120, 60);

    /// <summary>Checkbox families: one tick enables every block id of the family.</summary>
    private static readonly (string Key, string En, string Vi, string[] Ids)[] BlockFamilies =
    [
        ("Diamond", "Diamond", "Kim cương (Diamond)", ["diamond_ore", "deepslate_diamond_ore"]),
        ("Debris", "Debris", "Mảnh cổ đại (Debris)", ["ancient_debris"]),
        ("Emerald", "Emerald", "Ngọc lục bảo (Emerald)", ["emerald_ore", "deepslate_emerald_ore"]),
        ("Gold", "Gold", "Vàng (Gold)", ["gold_ore", "deepslate_gold_ore", "nether_gold_ore"]),
        ("Iron", "Iron", "Sắt (Iron)", ["iron_ore", "deepslate_iron_ore"]),
        ("Copper", "Copper", "Đồng (Copper)", ["copper_ore", "deepslate_copper_ore"]),
        ("Lapis", "Lapis", "Lưu ly (Lapis)", ["lapis_ore", "deepslate_lapis_ore"]),
        ("Redstone", "Redstone", "Đá đỏ (Redstone)", ["redstone_ore", "deepslate_redstone_ore"]),
        ("Coal", "Coal", "Than (Coal)", ["coal_ore", "deepslate_coal_ore"]),
        ("Quartz", "Quartz", "Thạch anh (Quartz)", ["nether_quartz_ore"]),
        ("Spawner", "Spawner", "Lồng triệu hồi (Spawner)", ["spawner", "trial_spawner"]),
        ("Amethyst", "Amethyst", "Thạch anh tím (Amethyst)", ["amethyst_cluster", "budding_amethyst"]),
    ];

    private readonly EspConfig _config;
    private readonly Action _onChanged;
    private readonly Dictionary<string, CheckBox> _familyChecks = new(StringComparer.Ordinal);
    private readonly Font _fontBase = new("Segoe UI", 9F, FontStyle.Regular, GraphicsUnit.Point);
    private readonly Font _fontBaseBold = new("Segoe UI", 9F, FontStyle.Bold, GraphicsUnit.Point);
    private readonly Font _fontHeader = new("Segoe UI", 8.5F, FontStyle.Regular, GraphicsUnit.Point);
    private readonly Font _fontFooter = new("Segoe UI", 8.5F, FontStyle.Bold, GraphicsUnit.Point);
    private readonly Font _fontHint = new("Segoe UI", 8F, FontStyle.Regular, GraphicsUnit.Point);
    private readonly Font _langFontRegular = new("Segoe UI", 8.25F, FontStyle.Regular, GraphicsUnit.Point);
    private readonly Font _langFontBold = new("Segoe UI", 8.25F, FontStyle.Bold, GraphicsUnit.Point);
    private readonly System.Windows.Forms.Timer _saveDebounceTimer;
    private bool _pendingDebouncedSave;
    private bool _suppressEvents;

    private Label _lblHeader = null!;
    private Button _btnLangEn = null!;
    private Button _btnLangVi = null!;

    private GroupBox _grpMaster = null!;
    private CheckBox _chkEspEnabled = null!;
    private CheckBox _chkBox3d = null!;
    private CheckBox _chkNametags = null!;
    private CheckBox _chkTrajectories = null!;
    private CheckBox _chkAutoSwapTool = null!;
    private CheckBox _chkAutoShield = null!;
    private CheckBox _chkTracers = null!;
    private CheckBox _chkShowHeldItem = null!;
    private CheckBox _chkShowHud = null!;
    private Label _lblTracerOrigin = null!;
    private Button _btnTracerBottom = null!;
    private Button _btnTracerCenter = null!;

    private GroupBox _grpEntities = null!;
    private CheckBox _chkPlayers = null!;
    private CheckBox _chkHostiles = null!;
    private CheckBox _chkPassives = null!;
    private CheckBox _chkItems = null!;
    private Label _lblEntityFilter = null!;
    private TextBox _txtEntityFilter = null!;
    private Label _lblMaxDist = null!;
    private NumericUpDown _numMaxDist = null!;

    private GroupBox _grpBlocks = null!;
    private CheckBox _chkStorage = null!;
    private CheckBox _chkBlockEsp = null!;
    private CheckBox _chkBlockLabels = null!;
    private CheckBox _chkLavaEsp = null!;
    private Label _lblTypes = null!;
    private Label _lblBlockIds = null!;
    private TextBox _txtBlockIds = null!;
    private Label _lblRadius = null!;
    private NumericUpDown _numRadius = null!;

    private GroupBox _grpHitbox = null!;
    private CheckBox _chkHitbox = null!;
    private NumericUpDown _numHitbox = null!;
    private CheckBox _chkHitboxPlayersOnly = null!;
    private Label _lblHitboxHint = null!;

    private GroupBox _grpWaypoints = null!;
    private Label _lblWaypointsHint = null!;
    private TextBox _txtWaypoints = null!;
    private Button _btnSampleWaypoint = null!;
    private Button _btnClearWaypoints = null!;

    private Label _lblFooter = null!;

    public bool IsStreamProofVerified { get; private set; }
    public int LastAffinityError { get; private set; }

    public SettingsForm(EspConfig config, Action onChanged)
    {
        _config = config;
        _onChanged = onChanged;

        _saveDebounceTimer = new System.Windows.Forms.Timer { Interval = 150 };
        _saveDebounceTimer.Tick += (_, _) => FlushPendingSave();

        FormBorderStyle = FormBorderStyle.FixedToolWindow;
        TopMost = true;
        ShowInTaskbar = false;
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = BgDark;
        ForeColor = TextPrimary;
        Font = _fontBase;
        int maxClientH = Math.Max(640, (Screen.PrimaryScreen?.WorkingArea.Height ?? 960) - 72);
        ClientSize = new Size(444, Math.Min(1046, maxClientH));
        AutoScroll = true;
        KeyPreview = true;

        BuildUi();
        SyncFromConfig();
        ApplyLocalization();
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        ApplyStreamProofAffinity();
    }

    protected override void SetVisibleCore(bool value)
    {
        if (value && !EnsureStreamProof(out int err))
        {
            Console.Error.WriteLine($"[FATAL] Refusing to show Settings Menu: SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE) failed (GetLastError={err}).");
            base.SetVisibleCore(false);
            return;
        }
        base.SetVisibleCore(value);
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (e.CloseReason == CloseReason.UserClosing)
        {
            CommitPendingHitboxText();
            ValidateChildren();
            FlushPendingSave();
            e.Cancel = true;
            Hide();
            return;
        }
        base.OnFormClosing(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            FlushPendingSave();
            _saveDebounceTimer.Dispose();
            _fontBase.Dispose();
            _fontBaseBold.Dispose();
            _fontHeader.Dispose();
            _fontFooter.Dispose();
            _fontHint.Dispose();
            _langFontRegular.Dispose();
            _langFontBold.Dispose();
        }
        base.Dispose(disposing);
    }

    public void FlushPendingSave()
    {
        if (!_pendingDebouncedSave)
            return;
        _pendingDebouncedSave = false;
        _saveDebounceTimer.Stop();
        _onChanged();
    }

    private void ScheduleDebouncedSave()
    {
        _pendingDebouncedSave = true;
        _saveDebounceTimer.Stop();
        _saveDebounceTimer.Start();
    }

    public bool EnsureStreamProof(out int lastError)
    {
        if (!IsHandleCreated)
            CreateHandle();

        if (!IsStreamProofVerified)
            ApplyStreamProofAffinity();

        lastError = LastAffinityError;
        return IsStreamProofVerified;
    }

    /// <summary>
    /// Reads the live affinity instead of trusting the boot-time flag. DWM/driver
    /// restarts can drop WDA_EXCLUDEFROMCAPTURE without recreating the window.
    /// </summary>
    public bool VerifyStillStreamProof()
    {
        if (!IsHandleCreated || Handle == IntPtr.Zero)
            return false;
        if (GetWindowDisplayAffinity(Handle, out uint affinity) && affinity == WDA_EXCLUDEFROMCAPTURE)
            return true;

        ApplyStreamProofAffinity();
        return IsStreamProofVerified
            && GetWindowDisplayAffinity(Handle, out uint restored)
            && restored == WDA_EXCLUDEFROMCAPTURE;
    }

    private void ApplyStreamProofAffinity()
    {
        if (Handle == IntPtr.Zero)
        {
            IsStreamProofVerified = false;
            LastAffinityError = -1;
            return;
        }

        bool ok = SetWindowDisplayAffinity(Handle, WDA_EXCLUDEFROMCAPTURE);
        LastAffinityError = ok ? 0 : Marshal.GetLastWin32Error();
        IsStreamProofVerified = ok;
        if (!ok)
        {
            Console.Error.WriteLine($"[FATAL] SettingsForm SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE) failed (GetLastError={LastAffinityError}).");
        }
    }

    public void SetLanguage(string language)
    {
        string normalized = EspConfig.NormalizeLanguage(language);
        bool changed = !string.Equals(_config.Language, normalized, StringComparison.Ordinal);
        _config.Language = normalized;
        ApplyLocalization();
        if (changed && !_suppressEvents)
        {
            _pendingDebouncedSave = false;
            _saveDebounceTimer.Stop();
            _onChanged();
        }
    }

    public void SetTracerOrigin(string origin)
    {
        string normalized = EspConfig.NormalizeTracerOrigin(origin);
        bool changed = !string.Equals(_config.TracerOrigin, normalized, StringComparison.Ordinal);
        _config.TracerOrigin = normalized;
        StyleTracerOriginButtons();
        if (changed && !_suppressEvents)
        {
            _pendingDebouncedSave = false;
            _saveDebounceTimer.Stop();
            _onChanged();
        }
    }

    public void SyncFromConfig()
    {
        _suppressEvents = true;
        try
        {
            _config.Normalize();
            _chkEspEnabled.Checked = _config.EspEnabled;
            _chkBox3d.Checked = _config.Box3d;
            _chkNametags.Checked = _config.Nametags;
            _chkTrajectories.Checked = _config.Trajectories;
            _chkAutoSwapTool.Checked = _config.AutoSwapTool;
            _chkAutoShield.Checked = _config.AutoShield;
            _chkTracers.Checked = _config.Tracers;
            _chkShowHeldItem.Checked = _config.ShowHeldItem;
            _chkShowHud.Checked = _config.ShowHud;

            _chkPlayers.Checked = _config.ShowPlayers;
            _chkHostiles.Checked = _config.ShowHostiles;
            _chkPassives.Checked = _config.ShowPassives;
            _chkItems.Checked = _config.ShowItems;
            if (_txtEntityFilter.Text != _config.EntityFilter)
                _txtEntityFilter.Text = _config.EntityFilter;
            int maxDist = Math.Clamp(_config.MaxEspDistance, EspConfig.MinMaxEspDistance, EspConfig.MaxMaxEspDistance);
            if ((int)_numMaxDist.Value != maxDist)
                _numMaxDist.Value = maxDist;

            _chkStorage.Checked = _config.ShowStorage;
            _chkBlockEsp.Checked = _config.BlockEsp;
            _chkBlockLabels.Checked = _config.BlockLabels;
            _chkLavaEsp.Checked = _config.LavaEsp;
            if (_txtBlockIds.Text != _config.BlockIds)
                _txtBlockIds.Text = _config.BlockIds;
            SyncFamilyChecks(_config.BlockIds);

            int radius = Math.Clamp(_config.BlockRadius, EspConfig.MinBlockRadius, EspConfig.MaxBlockRadius);
            if ((int)_numRadius.Value != radius)
                _numRadius.Value = radius;

            float expand = Math.Clamp(_config.HitboxExpand, EspConfig.MinHitboxExpand, EspConfig.MaxHitboxExpand);
            _chkHitbox.Checked = expand > 0f;
            if (Math.Abs((float)_numHitbox.Value - expand) > 0.001f)
                _numHitbox.Value = (decimal)Math.Round(expand, 2);
            _chkHitboxPlayersOnly.Checked = _config.HitboxPlayersOnly;
            UpdateHitboxControls();

            if (_txtWaypoints.Text != _config.Waypoints)
                _txtWaypoints.Text = _config.Waypoints;

            ApplyLocalization();
        }
        finally
        {
            _suppressEvents = false;
        }
    }

    private void ApplyLocalization()
    {
        bool vi = EspConfig.NormalizeLanguage(_config.Language) == EspConfig.LangVi;

        Text = vi
            ? "External ESP v2.3 — Menu Điều Khiển (Ẩn Stream)"
            : "External ESP v2.3 — Director Menu (Stream-Proof)";

        _lblHeader.Text = vi ? "Ngôn ngữ / Language:" : "Language / Ngôn ngữ:";
        StylePillButton(_btnLangEn, active: !vi);
        StylePillButton(_btnLangVi, active: vi);

        // Master / Render
        _grpMaster.Text = vi ? "Tổng quan / Hiển thị" : "Master / Render";
        _chkEspEnabled.Text = vi ? "Bật ESP (F8)" : "ESP Enabled (F8)";
        _chkBox3d.Text = vi ? "Khung 3D chuẩn" : "3D Wireframe Boxes";
        _chkNametags.Text = vi ? "Nametag & Thanh máu (Người / Quái)" : "Nametags & HP Bars (Players / Mobs)";
        _chkTrajectories.Text = vi ? "Quỹ đạo bay (Cung / Ngọc / Wind Charge / Thuốc)" : "Trajectories (Bow / Pearl / Wind / Potions)";
        _chkAutoSwapTool.Text = vi ? "Tự đổi công cụ & Rìu đánh nhau (AutoSwap)" : "AutoSwap Tool & Axe Combat";
        _chkAutoShield.Text = vi ? "Tự động giơ khiên (Auto Shield)" : "Auto Shield (Block Threats)";
        _chkTracers.Text = vi ? "Đường dẫn Tracers (Người / Điểm / Rương)" : "Tracers (Snaplines to Players/Cues/Chests)";
        _chkShowHeldItem.Text = vi ? "Hiện vật phẩm đang cầm" : "Show Player Held Item";
        _chkShowHud.Text = vi ? "Hiện thanh trạng thái (FPS / Ẩn stream)" : "Show Status HUD (FPS / Stream-Proof)";
        _lblTracerOrigin.Text = vi ? "Điểm gốc Tracer:" : "Tracer Origin:";
        _btnTracerBottom.Text = vi ? "Đáy" : "Bottom";
        _btnTracerCenter.Text = vi ? "Tâm" : "Center";
        StyleTracerOriginButtons();

        // Entities
        _grpEntities.Text = vi ? "Thực thể (Entities)" : "Entities";
        _chkPlayers.Text = vi ? "Người chơi" : "Players";
        _chkHostiles.Text = vi ? "Quái thù địch" : "Hostiles";
        _chkPassives.Text = vi ? "Động vật / Hiền" : "Passives";
        _chkItems.Text = vi ? "Vật phẩm rơi" : "Items";
        _lblEntityFilter.Text = vi ? "Lọc tên / ID Entity:" : "Entity Filter:";
        _txtEntityFilter.PlaceholderText = vi ? "vd: enderman,zombie (trống = tất cả)" : "e.g. zombie,villager (blank = all)";
        _lblMaxDist.Text = vi ? "Khoảng cách ESP tối đa:" : "Max ESP Distance:";

        // Blocks
        _grpBlocks.Text = vi ? "Khối (Blocks)" : "Blocks";
        _chkStorage.Text = vi ? "ESP Rương / Kho" : "Storage ESP";
        _chkBlockEsp.Text = vi ? "Block ESP (tùy chọn)" : "Block ESP (custom)";
        _chkBlockLabels.Text = vi ? "Hiện tên block" : "Show block names";
        _chkLavaEsp.Text = vi ? "ESP Dung nham (Lava)" : "Lava ESP";
        _lblTypes.Text = vi ? "Loại block (tick để bật ESP):" : "Block types (tick = ESP on):";
        foreach (var (key, en, viText, _) in BlockFamilies)
        {
            if (_familyChecks.TryGetValue(key, out CheckBox? chk))
                chk.Text = vi ? viText : en;
        }
        _lblBlockIds.Text = vi ? "ID block bổ sung:" : "Extra block IDs:";
        _lblRadius.Text = vi ? "Bán kính (block):" : "Radius (blocks):";

        // Hitbox
        _grpHitbox.Text = vi ? "Mở rộng Hitbox (client-side)" : "Hitbox (client-side)";
        _chkHitbox.Text = vi ? "Mở rộng hitbox" : "Expand hitbox";
        _chkHitboxPlayersOnly.Text = vi ? "Chỉ người chơi" : "Players only";
        _lblHitboxHint.Text = vi
            ? "Nới vùng đánh trúng (hỗ trợ cả giáo 26.3; tắt \"Chỉ người chơi\" để đánh mob)."
            : "Widens crosshair & 26.3 spear raycast (uncheck \"Players only\" for mobs).";

        // Waypoints
        _grpWaypoints.Text = vi ? "Điểm đánh dấu kịch bản (Waypoints)" : "Director Waypoints / Cues";
        _lblWaypointsHint.Text = vi
            ? "Định dạng: Scene1:100,64,-200;CamA:120,70,-185:#FF55FF"
            : "Format: Scene1:100,64,-200;CamA:120,70,-185:#FF55FF";
        _txtWaypoints.PlaceholderText = vi
            ? "Canh1:100,64,-200;CongBoss:0,70,0:#FF55FF"
            : "Scene1:100,64,-200;BossGate:0,70,0:#FF55FF";
        _btnSampleWaypoint.Text = vi ? "+Mẫu" : "+Sample";
        _btnClearWaypoints.Text = vi ? "Xóa" : "Clear";

        // Footer
        _lblFooter.Text = vi
            ? "F8: Bật/Tắt ESP | F9: Mở/Ẩn Menu | Ẩn khỏi OBS"
            : "F8: Toggle ESP | F9: Toggle Menu | Hidden from OBS";
    }

    private void StyleTracerOriginButtons()
    {
        bool isCenter = EspConfig.NormalizeTracerOrigin(_config.TracerOrigin) == EspConfig.TracerCenter;
        StylePillButton(_btnTracerBottom, active: !isCenter);
        StylePillButton(_btnTracerCenter, active: isCenter);
    }

    private void StylePillButton(Button btn, bool active)
    {
        btn.BackColor = active ? ActivePillBg : InputBg;
        btn.ForeColor = active ? AccentCyan : TextMuted;
        btn.FlatAppearance.BorderColor = active ? AccentCyan : BorderSubtle;
        Font desired = active ? _langFontBold : _langFontRegular;
        if (!ReferenceEquals(btn.Font, desired))
            btn.Font = desired;
    }

    private void BuildUi()
    {
        int x = 12;
        int w = 404;
        int y = 8;

        // --- Language header bar ---
        _lblHeader = new Label
        {
            Location = new Point(x, y + 4),
            Size = new Size(w - 92, 18),
            ForeColor = TextMuted,
            Font = _fontHeader
        };
        _btnLangEn = MakeSmallButton("EN", x + w - 84, y, 40, TextMuted);
        _btnLangEn.Click += (_, _) => SetLanguage(EspConfig.LangEn);
        _btnLangVi = MakeSmallButton("VI", x + w - 40, y, 40, AccentCyan);
        _btnLangVi.Click += (_, _) => SetLanguage(EspConfig.LangVi);
        Controls.AddRange([_lblHeader, _btnLangEn, _btnLangVi]);
        y += 30;

        // --- Master / Render ---
        _grpMaster = MakeSection("", x, y, w, 254);
        _chkEspEnabled = MakeCheck("", 12, 22, true, AccentGreen);
        _chkBox3d = MakeCheck("", 12, 44);
        _chkNametags = MakeCheck("", 12, 66);
        _chkTrajectories = MakeCheck("", 12, 88);
        _chkAutoSwapTool = MakeCheck("", 12, 110);
        _chkAutoShield = MakeCheck("", 12, 132);
        _chkTracers = MakeCheck("", 12, 154);
        _chkShowHeldItem = MakeCheck("", 12, 176);
        _chkShowHud = MakeCheck("", 12, 198);

        _lblTracerOrigin = new Label
        {
            Location = new Point(12, 225),
            AutoSize = true,
            ForeColor = TextMuted
        };
        _btnTracerBottom = MakeSmallButton("Bottom", 148, 221, 68, AccentCyan);
        _btnTracerBottom.Click += (_, _) => SetTracerOrigin(EspConfig.TracerBottom);
        _btnTracerCenter = MakeSmallButton("Center", 222, 221, 68, TextMuted);
        _btnTracerCenter.Click += (_, _) => SetTracerOrigin(EspConfig.TracerCenter);

        _grpMaster.Controls.AddRange([
            _chkEspEnabled, _chkBox3d, _chkNametags, _chkTrajectories,
            _chkAutoSwapTool, _chkAutoShield, _chkTracers, _chkShowHeldItem, _chkShowHud,
            _lblTracerOrigin, _btnTracerBottom, _btnTracerCenter
        ]);
        Controls.Add(_grpMaster);
        y += _grpMaster.Height + 10;

        // --- Entities ---
        _grpEntities = MakeSection("", x, y, w, 156);
        _chkPlayers = MakeCheck("", 12, 22);
        _chkHostiles = MakeCheck("", 204, 22);
        _chkPassives = MakeCheck("", 12, 44);
        _chkItems = MakeCheck("", 204, 44);

        _lblEntityFilter = new Label
        {
            Location = new Point(12, 70),
            AutoSize = true,
            ForeColor = TextMuted
        };
        _txtEntityFilter = MakeTextBox(12, 90, w - 24, "");

        _lblMaxDist = new Label
        {
            Location = new Point(12, 123),
            AutoSize = true,
            ForeColor = TextMuted
        };
        _numMaxDist = new NumericUpDown
        {
            Location = new Point(188, 120),
            Size = new Size(76, 23),
            Minimum = EspConfig.MinMaxEspDistance,
            Maximum = EspConfig.MaxMaxEspDistance,
            Increment = 16,
            Value = EspConfig.DefaultMaxEspDistance,
            BackColor = InputBg,
            ForeColor = TextPrimary,
            BorderStyle = BorderStyle.FixedSingle
        };
        _numMaxDist.ValueChanged += OnControlChanged;

        _grpEntities.Controls.AddRange([
            _chkPlayers, _chkHostiles, _chkPassives, _chkItems,
            _lblEntityFilter, _txtEntityFilter, _lblMaxDist, _numMaxDist
        ]);
        Controls.Add(_grpEntities);
        y += _grpEntities.Height + 10;

        // --- Blocks ---
        _grpBlocks = MakeSection("", x, y, w, 322);
        _chkStorage = MakeCheck("", 12, 22);
        _chkBlockEsp = MakeCheck("", 204, 22);
        _chkBlockLabels = MakeCheck("", 12, 44);
        _chkLavaEsp = MakeCheck("", 204, 44, false, AccentOrange);

        _lblTypes = new Label
        {
            Location = new Point(12, 72),
            AutoSize = true,
            ForeColor = TextMuted
        };

        var blockPanel = new Panel
        {
            Location = new Point(12, 92),
            Size = new Size(w - 24, 136),
            BackColor = InputBg,
            BorderStyle = BorderStyle.FixedSingle
        };
        var blockFlow = new FlowLayoutPanel
        {
            Dock = DockStyle.Fill,
            FlowDirection = FlowDirection.TopDown,
            WrapContents = true,
            BackColor = InputBg,
            Padding = new Padding(4, 3, 2, 2)
        };
        foreach (var (key, en, _, ids) in BlockFamilies)
        {
            var chk = new CheckBox
            {
                Text = en,
                Width = 182,
                Height = 21,
                AutoSize = false,
                FlatStyle = FlatStyle.Standard,
                ForeColor = TextPrimary,
                BackColor = InputBg,
                Tag = ids
            };
            chk.CheckedChanged += (_, _) => OnFamilyChanged(key, chk);
            _familyChecks[key] = chk;
            blockFlow.Controls.Add(chk);
        }
        blockPanel.Controls.Add(blockFlow);

        _lblBlockIds = new Label
        {
            Location = new Point(12, 236),
            AutoSize = true,
            ForeColor = TextMuted
        };
        _txtBlockIds = MakeTextBox(12, 254, w - 24, "diamond_ore,ancient_debris,spawner...");

        _lblRadius = new Label
        {
            Location = new Point(12, 288),
            AutoSize = true,
            ForeColor = TextMuted
        };
        _numRadius = new NumericUpDown
        {
            Location = new Point(140, 285),
            Size = new Size(72, 23),
            Minimum = EspConfig.MinBlockRadius,
            Maximum = EspConfig.MaxBlockRadius,
            Value = 48,
            BackColor = InputBg,
            ForeColor = TextPrimary,
            BorderStyle = BorderStyle.FixedSingle
        };
        _numRadius.ValueChanged += OnControlChanged;

        _grpBlocks.Controls.AddRange([
            _chkStorage, _chkBlockEsp, _chkBlockLabels, _chkLavaEsp,
            _lblTypes, blockPanel, _lblBlockIds, _txtBlockIds, _lblRadius, _numRadius
        ]);
        Controls.Add(_grpBlocks);
        y += _grpBlocks.Height + 10;

        // --- Hitbox ---
        _grpHitbox = MakeSection("", x, y, w, 112);
        _chkHitbox = MakeCheck("", 12, 22);
        _chkHitbox.CheckedChanged += OnHitboxToggle;
        _numHitbox = new HitboxNumericUpDown
        {
            Location = new Point(204, 20),
            Size = new Size(72, 23),
            Minimum = (decimal)EspConfig.MinHitboxExpand,
            Maximum = (decimal)EspConfig.MaxHitboxExpand,
            DecimalPlaces = 2,
            Increment = 0.05m,
            Value = 0m,
            BackColor = InputBg,
            ForeColor = TextPrimary,
            BorderStyle = BorderStyle.FixedSingle
        };
        _numHitbox.ValueChanged += OnControlChanged;
        _numHitbox.TextChanged += OnHitboxTextChanged;
        _numHitbox.Validating += (_, _) => CommitPendingHitboxText();

        _chkHitboxPlayersOnly = MakeCheck("", 12, 48);

        _lblHitboxHint = new Label
        {
            Location = new Point(12, 72),
            Size = new Size(w - 24, 34),
            ForeColor = TextMuted,
            Font = _fontHint
        };

        _grpHitbox.Controls.AddRange([_chkHitbox, _numHitbox, _chkHitboxPlayersOnly, _lblHitboxHint]);
        Controls.Add(_grpHitbox);
        y += _grpHitbox.Height + 10;

        // --- Director Waypoints / Cues ---
        _grpWaypoints = MakeSection("", x, y, w, 102);
        _lblWaypointsHint = new Label
        {
            Location = new Point(12, 20),
            Size = new Size(w - 24, 18),
            ForeColor = TextMuted,
            Font = _fontHint
        };
        _txtWaypoints = MakeTextBox(12, 40, w - 24, "");

        _btnSampleWaypoint = MakeSmallButton("", 12, 68, 76, AccentCyan);
        _btnSampleWaypoint.Click += (_, _) => AddSampleWaypoint();

        _btnClearWaypoints = MakeSmallButton("", 94, 68, 64, TextMuted);
        _btnClearWaypoints.Click += (_, _) => ClearWaypoints();

        _grpWaypoints.Controls.AddRange([_lblWaypointsHint, _txtWaypoints, _btnSampleWaypoint, _btnClearWaypoints]);
        Controls.Add(_grpWaypoints);
        y += _grpWaypoints.Height + 10;

        // --- Footer hint ---
        _lblFooter = new Label
        {
            Location = new Point(x, y),
            Size = new Size(w, 22),
            TextAlign = ContentAlignment.MiddleCenter,
            ForeColor = AccentCyan,
            Font = _fontFooter
        };
        Controls.Add(_lblFooter);
        AutoScrollMinSize = new Size(0, y + 28);
    }

    private GroupBox MakeSection(string title, int x, int y, int width, int height)
    {
        return new GroupBox
        {
            Text = title,
            Location = new Point(x, y),
            Size = new Size(width, height),
            BackColor = SurfaceDark,
            ForeColor = AccentCyan,
            FlatStyle = FlatStyle.Flat
        };
    }

    private CheckBox MakeCheck(string text, int x, int y, bool bold = false, Color? color = null)
    {
        var chk = new CheckBox
        {
            Text = text,
            Location = new Point(x, y),
            AutoSize = true,
            ForeColor = color ?? TextPrimary,
            BackColor = SurfaceDark,
            FlatStyle = FlatStyle.Standard,
            Font = bold ? _fontBaseBold : _fontBase
        };
        chk.CheckedChanged += OnControlChanged;
        return chk;
    }

    private TextBox MakeTextBox(int x, int y, int width, string placeholder)
    {
        var tb = new TextBox
        {
            Location = new Point(x, y),
            Size = new Size(width, 23),
            BackColor = InputBg,
            ForeColor = TextPrimary,
            BorderStyle = BorderStyle.FixedSingle,
            PlaceholderText = placeholder
        };
        tb.TextChanged += OnTextBoxChanged;
        tb.Leave += (_, _) => FlushPendingSave();
        return tb;
    }

    private Button MakeSmallButton(string text, int x, int y, int width, Color foreColor)
    {
        var btn = new Button
        {
            Text = text,
            Location = new Point(x, y),
            Size = new Size(width, 24),
            BackColor = InputBg,
            ForeColor = foreColor,
            FlatStyle = FlatStyle.Flat,
            Font = _langFontRegular,
            TabStop = true
        };
        btn.FlatAppearance.BorderColor = BorderSubtle;
        btn.FlatAppearance.BorderSize = 1;
        return btn;
    }

    internal void AddSampleWaypoint()
    {
        const string sample = "Cue1:0,70,0:#FF66FF";
        string cur = _txtWaypoints.Text.Trim();
        if (cur.Contains("Cue1:", StringComparison.OrdinalIgnoreCase))
            return;

        _txtWaypoints.Text = string.IsNullOrEmpty(cur)
            ? sample
            : cur.EndsWith(';') ? cur + sample : cur + ";" + sample;
        FlushPendingSave();
    }

    internal void ClearWaypoints()
    {
        _txtWaypoints.Text = "";
        FlushPendingSave();
    }

    internal bool TryApplyHitboxText(string rawText)
    {
        if (!TryParseHitboxValue(rawText, out float parsed))
            return false;

        _config.HitboxExpand = _chkHitbox.Checked ? parsed : 0f;
        _config.HitboxPlayersOnly = _chkHitboxPlayersOnly.Checked;
        _pendingDebouncedSave = false;
        _saveDebounceTimer.Stop();
        _onChanged();
        return true;
    }

    internal void CommitPendingHitboxText()
    {
        if (_suppressEvents || !_chkHitbox.Checked)
            return;
        if (!TryParseHitboxValue(_numHitbox.Text, out float parsed))
            return;

        decimal target = (decimal)parsed;
        if (_numHitbox.Value != target)
        {
            bool prev = _suppressEvents;
            _suppressEvents = true;
            try
            {
                _numHitbox.Value = target;
            }
            finally
            {
                _suppressEvents = prev;
            }
        }
        _config.HitboxExpand = parsed;
    }

    private static bool TryParseHitboxValue(string? rawText, out float value)
    {
        value = 0f;
        string normalized = (rawText ?? "").Trim().Replace(',', '.');
        if (!float.TryParse(normalized, NumberStyles.Float, CultureInfo.InvariantCulture, out float parsed))
            return false;
        if (!float.IsFinite(parsed) || parsed < EspConfig.MinHitboxExpand || parsed > EspConfig.MaxHitboxExpand)
            return false;
        value = MathF.Round(parsed, 2);
        return true;
    }

    // --- Block family <-> CSV sync -------------------------------------------------

    private static List<string> SplitIds(string csv) =>
        csv.Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries).ToList();

    private static bool ContainsId(List<string> tokens, string id) =>
        tokens.Exists(t => string.Equals(t, id, StringComparison.OrdinalIgnoreCase) ||
                           string.Equals(t, "minecraft:" + id, StringComparison.OrdinalIgnoreCase));

    private void SyncFamilyChecks(string csv)
    {
        bool prev = _suppressEvents;
        _suppressEvents = true;
        try
        {
            List<string> tokens = SplitIds(csv);
            foreach (var (key, _, _, ids) in BlockFamilies)
            {
                if (_familyChecks.TryGetValue(key, out CheckBox? chk))
                    chk.Checked = Array.Exists(ids, id => ContainsId(tokens, id));
            }
        }
        finally
        {
            _suppressEvents = prev;
        }
    }

    private void OnFamilyChanged(string key, CheckBox chk)
    {
        if (_suppressEvents) return;

        string[] ids = BlockFamilies.First(f => f.Key == key).Ids;
        var tokens = SplitIds(_txtBlockIds.Text);

        if (chk.Checked)
        {
            foreach (string id in ids)
            {
                if (!ContainsId(tokens, id))
                    tokens.Add(id);
            }
        }
        else
        {
            tokens.RemoveAll(t => Array.Exists(ids, id =>
                string.Equals(t, id, StringComparison.OrdinalIgnoreCase) ||
                string.Equals(t, "minecraft:" + id, StringComparison.OrdinalIgnoreCase)));
        }

        string csv = string.Join(",", tokens);
        if (_txtBlockIds.Text != csv)
        {
            _txtBlockIds.Text = csv;
            FlushPendingSave();
        }
        else
        {
            OnControlChanged(this, EventArgs.Empty);
        }
    }

    // --- Event plumbing ------------------------------------------------------------

    private void UpdateHitboxControls()
    {
        bool on = _chkHitbox.Checked;
        _numHitbox.Enabled = on;
        if (!on && _numHitbox.Value != 0m)
        {
            bool prev = _suppressEvents;
            _suppressEvents = true;
            _numHitbox.Value = 0m;
            _suppressEvents = prev;
        }
        else if (on && _numHitbox.Value == 0m)
        {
            bool prev = _suppressEvents;
            _suppressEvents = true;
            _numHitbox.Value = 0.3m;
            _suppressEvents = prev;
        }
    }

    private void OnHitboxToggle(object? sender, EventArgs e)
    {
        if (_suppressEvents) return;
        UpdateHitboxControls();
        OnControlChanged(sender, e);
    }

    private void OnHitboxTextChanged(object? sender, EventArgs e)
    {
        if (_suppressEvents || !_chkHitbox.Checked) return;
        TryApplyHitboxText(_numHitbox.Text);
    }

    private void ApplyControlValuesToConfig(object? sender)
    {
        _config.EspEnabled = _chkEspEnabled.Checked;
        _config.Box3d = _chkBox3d.Checked;
        _config.Nametags = _chkNametags.Checked;
        _config.Trajectories = _chkTrajectories.Checked;
        _config.AutoSwapTool = _chkAutoSwapTool.Checked;
        _config.AutoShield = _chkAutoShield.Checked;
        _config.Tracers = _chkTracers.Checked;
        _config.ShowHeldItem = _chkShowHeldItem.Checked;
        _config.ShowHud = _chkShowHud.Checked;

        _config.ShowPlayers = _chkPlayers.Checked;
        _config.ShowHostiles = _chkHostiles.Checked;
        _config.ShowPassives = _chkPassives.Checked;
        _config.ShowItems = _chkItems.Checked;
        _config.EntityFilter = _txtEntityFilter.Text.Trim();
        _config.MaxEspDistance = (int)_numMaxDist.Value;

        _config.ShowStorage = _chkStorage.Checked;
        _config.BlockEsp = _chkBlockEsp.Checked;
        _config.BlockLabels = _chkBlockLabels.Checked;
        _config.LavaEsp = _chkLavaEsp.Checked;
        _config.BlockIds = _txtBlockIds.Text.Trim();
        _config.BlockRadius = (int)_numRadius.Value;

        _config.HitboxExpand = _chkHitbox.Checked
            ? (TryParseHitboxValue(_numHitbox.Text, out float typedExpand) ? typedExpand : (float)_numHitbox.Value)
            : 0f;
        _config.HitboxPlayersOnly = _chkHitboxPlayersOnly.Checked;
        _config.Waypoints = _txtWaypoints.Text.Trim();

        if (ReferenceEquals(sender, _txtBlockIds))
            SyncFamilyChecks(_config.BlockIds);
    }

    private void OnTextBoxChanged(object? sender, EventArgs e)
    {
        if (_suppressEvents) return;
        ApplyControlValuesToConfig(sender);
        if (Visible)
            ScheduleDebouncedSave();
        else
            _onChanged();
    }

    private void OnControlChanged(object? sender, EventArgs e)
    {
        if (_suppressEvents) return;
        ApplyControlValuesToConfig(sender);
        _pendingDebouncedSave = false;
        _saveDebounceTimer.Stop();
        _onChanged();
    }

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool SetWindowDisplayAffinity(IntPtr hWnd, uint dwAffinity);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool GetWindowDisplayAffinity(IntPtr hWnd, out uint dwAffinity);

    private sealed class HitboxNumericUpDown : NumericUpDown
    {
        private bool _validating;

        [System.Diagnostics.CodeAnalysis.AllowNull]
        public override string Text
        {
            get => base.Text;
            set
            {
                if (!string.IsNullOrWhiteSpace(value))
                {
                    string normalized = value.Trim().Replace(',', '.');
                    if (decimal.TryParse(normalized, NumberStyles.Float, CultureInfo.InvariantCulture, out decimal val))
                    {
                        decimal clamped = Math.Clamp(val, Minimum, Maximum);
                        UserEdit = false;
                        Value = clamped;
                        base.Text = Value.ToString("0.00", CultureInfo.InvariantCulture);
                        return;
                    }
                }
                base.Text = value;
            }
        }

        protected override void ValidateEditText()
        {
            if (_validating) return;
            _validating = true;
            try
            {
                UserEdit = false;
                string raw = Text;
                if (!string.IsNullOrWhiteSpace(raw))
                {
                    string normalized = raw.Trim().Replace(',', '.');
                    if (decimal.TryParse(normalized, NumberStyles.Float, CultureInfo.InvariantCulture, out decimal val))
                    {
                        decimal clamped = Math.Clamp(val, Minimum, Maximum);
                        Value = clamped;
                        base.Text = Value.ToString("0.00", CultureInfo.InvariantCulture);
                        return;
                    }
                }
                base.ValidateEditText();
            }
            finally
            {
                _validating = false;
            }
        }

        protected override void UpdateEditText()
        {
            base.Text = Value.ToString("0.00", CultureInfo.InvariantCulture);
        }
    }
}
