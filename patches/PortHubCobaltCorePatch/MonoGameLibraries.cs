using System;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using HarmonyLib;

namespace PortHubCobaltCorePatch
{
    /// <summary>
    /// MonoGame 3.8.1 opens SDL2 and OpenAL with its own dlopen P/Invoke (FuncLoader.LoadLibrary). Called from managed
    /// code on Android, that dlopen resolves in the linker's default namespace and loads a second, uninitialised copy
    /// of libSDL2.so beside the one the launcher's SDL activity runs ("Video subsystem has not been initialized", no
    /// GL functions). .NET's NativeLibrary.Load resolves in the app's namespace and returns the launcher's copy.
    /// </summary>
    public static class MonoGameLibraries
    {
        public static void Install()
        {
            AppDomain.CurrentDomain.AssemblyLoad += (_, a) =>
            {
                if (a.LoadedAssembly.GetName().Name == "MonoGame.Framework") Patch(a.LoadedAssembly);
            };
        }

        private static void Patch(Assembly mg)
        {
            try
            {
                var loader = mg.GetType("MonoGame.Framework.Utilities.FuncLoader");
                var method = loader?.GetMethod("LoadLibrary", BindingFlags.Public | BindingFlags.Static, null, new[] { typeof(string) }, null);
                if (method == null)
                {
                    Console.WriteLine("[PortHub] MonoGame FuncLoader.LoadLibrary not found");
                    return;
                }
                new Harmony("dev.porthub.cobaltcore").Patch(method,
                    prefix: new HarmonyMethod(typeof(MonoGameLibraries), nameof(LoadLibrary_Prefix)) { priority = Priority.Last });
                Console.WriteLine("[PortHub] MonoGame libraries load through NativeLibrary");
            }
            catch (Exception e)
            {
                Console.WriteLine("[PortHub] MonoGame library patch failed: " + e);
            }
        }

        /// <summary>Runs after MonoGamePatch's prefix has turned Linux names (libSDL2-2.0.so.0) into Android ones.</summary>
        public static bool LoadLibrary_Prefix(string libname, ref IntPtr __result)
        {
            if (!NativeLibrary.TryLoad(libname, out __result) &&
                !NativeLibrary.TryLoad(Path.GetFileName(libname), out __result))
            {
                __result = IntPtr.Zero;
            }
            return false;
        }
    }
}
