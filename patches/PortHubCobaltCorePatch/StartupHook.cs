using System;
using System.IO;
using System.Reflection;

/// <summary>DOTNET_STARTUP_HOOKS entry point (global namespace); runs before the game's Main.</summary>
internal class StartupHook
{
    public static void Initialize() => PortHubCobaltCorePatch.Patcher.Initialize(IntPtr.Zero, 0);
}

namespace PortHubCobaltCorePatch
{
    /// <summary>
    /// Cobalt Core saves under ApplicationData/CobaltCore (on Windows %APPDATA%\CobaltCore, the folder Steam Cloud
    /// syncs). Here that would be inside the launcher's per-game data folder; the game's own
    /// FeatureFlags.OverrideSaveLocation moves it to PortHub/Cobalt Core/Saves on shared storage, where PortHub's
    /// Steam Cloud download puts the files and where they survive reinstalling the launcher.
    /// </summary>
    public static class Patcher
    {
        private static bool _done;

        public static int Initialize(IntPtr arg, int size)
        {
            if (_done) return 0;
            _done = true;
            MonoGameLibraries.Install();
            try
            {
                var game = Assembly.GetEntryAssembly();
                if (game != null) NoFmod.Install(game);
                var flags = game?.GetType("FeatureFlags");
                var field = flags?.GetField("OverrideSaveLocation", BindingFlags.Public | BindingFlags.Static);
                if (field == null)
                {
                    SteamLibrary.Install();
                    ScreenSize.Install();
                    Console.WriteLine("[PortHub] Cobalt Core: FeatureFlags.OverrideSaveLocation not found; saves stay in the default folder");
                    return 0;
                }
                var storage = Environment.GetEnvironmentVariable("EXTERNAL_STORAGE_DIRECTORY");
                if (string.IsNullOrEmpty(storage)) storage = "/storage/emulated/0";
                var saves = Path.Combine(storage, "PortHub", "Cobalt Core", "Saves");
                Directory.CreateDirectory(saves);
                field.SetValue(null, saves);
                Console.WriteLine("[PortHub] Cobalt Core saves: " + saves);
                return 0;
            }
            catch (Exception e)
            {
                Console.WriteLine("[PortHub] Cobalt Core patch failed: " + e);
                return -1;
            }
        }
    }
}
