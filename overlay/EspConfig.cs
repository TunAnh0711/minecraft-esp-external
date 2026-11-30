using System.Text.Json;
using System.Text.Json.Serialization;

namespace ExternalEspOverlay;

internal sealed class EspConfig
{
    public const string DefaultBlockIds = "diamond_ore,deepslate_diamond_ore,ancient_debris,spawner,emerald_ore";
    public const int MinBlockRadius = 16;
    public const int MaxBlockRadius = 96;
    public const int MinMaxEspDistance = 16;
    public const int MaxMaxEspDistance = 512;
    public const int DefaultMaxEspDistance = 128;
    public const float MinHitboxExpand = 0.0f;
    public const float MaxHitboxExpand = 1.0f;
    public const string LangVi = "vi";
    public const string LangEn = "en";
    public const string TracerBottom = "bottom";
    public const string TracerCenter = "center";

    private static readonly object s_ioLock = new();
    private static readonly JsonSerializerOptions s_jsonOptions = new()
    {
        WriteIndented = true,
        PropertyNameCaseInsensitive = true
    };

    [JsonPropertyName("espEnabled")]
    public bool EspEnabled { get; set; } = true;

    [JsonPropertyName("box3d")]
    public bool Box3d { get; set; } = true;

    [JsonPropertyName("showPlayers")]
    public bool ShowPlayers { get; set; } = true;

    [JsonPropertyName("showHostiles")]
    public bool ShowHostiles { get; set; } = true;

    [JsonPropertyName("showPassives")]
    public bool ShowPassives { get; set; } = true;

    [JsonPropertyName("showItems")]
    public bool ShowItems { get; set; } = true;

    [JsonPropertyName("entityFilter")]
    public string EntityFilter { get; set; } = "";

    [JsonPropertyName("nametags")]
    public bool Nametags { get; set; } = true;

    [JsonPropertyName("showStorage")]
    public bool ShowStorage { get; set; } = true;

    [JsonPropertyName("blockEsp")]
    public bool BlockEsp { get; set; } = true;

    [JsonPropertyName("blockIds")]
    public string BlockIds { get; set; } = DefaultBlockIds;

    [JsonPropertyName("blockRadius")]
    public int BlockRadius { get; set; } = 48;

    [JsonPropertyName("trajectories")]
    public bool Trajectories { get; set; } = true;

    [JsonPropertyName("autoSwapTool")]
    public bool AutoSwapTool { get; set; } = false;

    [JsonPropertyName("autoShield")]
    public bool AutoShield { get; set; } = false;

    [JsonPropertyName("blockLabels")]
    public bool BlockLabels { get; set; } = true;

    [JsonPropertyName("lavaEsp")]
    public bool LavaEsp { get; set; } = false;

    [JsonPropertyName("hitboxExpand")]
    public float HitboxExpand { get; set; } = 0f;

    [JsonPropertyName("hitboxPlayersOnly")]
    public bool HitboxPlayersOnly { get; set; } = true;

    [JsonPropertyName("tracers")]
    public bool Tracers { get; set; } = false;

    [JsonPropertyName("showHeldItem")]
    public bool ShowHeldItem { get; set; } = true;

    [JsonPropertyName("waypoints")]
    public string Waypoints { get; set; } = "";

    [JsonPropertyName("maxEspDistance")]
    public int MaxEspDistance { get; set; } = DefaultMaxEspDistance;

    [JsonPropertyName("showHud")]
    public bool ShowHud { get; set; } = true;

    [JsonPropertyName("tracerOrigin")]
    public string TracerOrigin { get; set; } = TracerBottom;

    [JsonPropertyName("language")]
    public string Language { get; set; } = LangVi;

    public static string DefaultPath =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".external-esp-config.json");

    public static string NormalizeLanguage(string? lang) =>
        string.Equals(lang?.Trim(), LangEn, StringComparison.OrdinalIgnoreCase) ? LangEn : LangVi;

    public static string NormalizeTracerOrigin(string? origin) =>
        string.Equals(origin?.Trim(), TracerCenter, StringComparison.OrdinalIgnoreCase) ? TracerCenter : TracerBottom;

    public void Normalize()
    {
        EntityFilter ??= "";
        BlockIds ??= DefaultBlockIds;
        Waypoints ??= "";
        BlockRadius = Math.Clamp(BlockRadius, MinBlockRadius, MaxBlockRadius);
        MaxEspDistance = Math.Clamp(MaxEspDistance, MinMaxEspDistance, MaxMaxEspDistance);
        HitboxExpand = float.IsFinite(HitboxExpand)
            ? Math.Clamp(MathF.Round(HitboxExpand, 2), MinHitboxExpand, MaxHitboxExpand)
            : MinHitboxExpand;
        TracerOrigin = NormalizeTracerOrigin(TracerOrigin);
        Language = NormalizeLanguage(Language);
    }

    public string ToJson()
    {
        Normalize();
        return JsonSerializer.Serialize(this, s_jsonOptions);
    }

    public static EspConfig? FromJson(string json)
    {
        try
        {
            var cfg = JsonSerializer.Deserialize<EspConfig>(json, s_jsonOptions);
            cfg?.Normalize();
            return cfg;
        }
        catch
        {
            return null;
        }
    }

    public static EspConfig LoadOrCreate(string path)
    {
        lock (s_ioLock)
        {
            if (File.Exists(path))
            {
                try
                {
                    string json = File.ReadAllText(path);
                    EspConfig? loaded = FromJson(json);
                    if (loaded is not null)
                        return loaded;
                }
                catch (Exception ex)
                {
                    Console.Error.WriteLine($"[WARN] Failed to read config '{path}': {ex.Message}. Using defaults.");
                }
            }

            var created = new EspConfig();
            created.SaveAtomic(path);
            return created;
        }
    }

    public bool SaveAtomic(string path)
    {
        lock (s_ioLock)
        {
            try
            {
                Normalize();
                string? dir = Path.GetDirectoryName(path);
                if (!string.IsNullOrEmpty(dir))
                    Directory.CreateDirectory(dir);

                string tmp = path + ".tmp";
                File.WriteAllText(tmp, ToJson());
                File.Move(tmp, path, overwrite: true);
                return true;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine($"[WARN] Failed to save config '{path}': {ex.Message}");
                return false;
            }
        }
    }
}
