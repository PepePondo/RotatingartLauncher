using System;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;

namespace PortHubCobaltCorePatch
{
    /// <summary>
    /// Games on Steamworks.NET stop when there's no Steam library. This points it at PortHub's stand-in
    /// (porthub/steam-stub), which the launcher keeps in its private files and names in PORTHUB_STEAM_API.
    /// </summary>
    public static class SteamLibrary
    {
        public static void Install()
        {
            var lib = Environment.GetEnvironmentVariable("PORTHUB_STEAM_API");
            if (string.IsNullOrEmpty(lib)) return;
            if (!File.Exists(lib))
            {
                Console.WriteLine("[PortHub] no stand-in Steam library at " + lib);
                return;
            }
            AppDomain.CurrentDomain.AssemblyLoad += (_, a) =>
            {
                var name = a.LoadedAssembly.GetName().Name;
                if (name == null || !name.StartsWith("Steamworks.NET", StringComparison.Ordinal)) return;
                try
                {
                    NativeLibrary.SetDllImportResolver(a.LoadedAssembly, (library, _, _) =>
                        library is "steam_api" or "steam_api64" && NativeLibrary.TryLoad(lib, out var handle) ? handle : IntPtr.Zero);
                    Console.WriteLine("[PortHub] " + name + " uses the stand-in Steam library");
                }
                catch (InvalidOperationException e)
                {
                    Console.WriteLine("[PortHub] " + name + " has its own way to find Steam: " + e.Message);
                }
            };
        }
    }
}
