using System;
using System.Reflection;
using System.Runtime.InteropServices;
using HarmonyLib;

namespace PortHubCobaltCorePatch
{
    /// <summary>
    /// Without FMOD on the device (or an FMOD that won't load), Cobalt Core's "loading fmod" step throws and the game
    /// stops. The game already works with no Audio object (every sound call goes through Audio.inst?.), so that one
    /// step is skipped and the game runs silently.
    /// </summary>
    public static class NoFmod
    {
        public static void Install(Assembly game)
        {
            try
            {
                if (NativeLibrary.TryLoad("libfmodstudio.so", out _))
                {
                    Console.WriteLine("[PortHub] FMOD is available");
                    return;
                }
                var db = game.GetType("DB");
                var method = db?.GetMethod("DoLoadingTaskAndLogIt", BindingFlags.Public | BindingFlags.Static);
                if (method == null) return;
                new Harmony("dev.porthub.cobaltcore.nofmod").Patch(method, prefix: new HarmonyMethod(typeof(NoFmod), nameof(Prefix)));
                Console.WriteLine("[PortHub] FMOD isn't available: Cobalt Core runs without sound");
            }
            catch (Exception e)
            {
                Console.WriteLine("[PortHub] no-FMOD patch failed: " + e);
            }
        }

        public static bool Prefix(ValueTuple<string, Action> job) => job.Item1 != "loading fmod";
    }
}
