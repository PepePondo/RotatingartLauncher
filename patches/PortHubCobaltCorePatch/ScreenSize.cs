using System;
using System.Reflection;
using System.Runtime.InteropServices;
using HarmonyLib;

namespace PortHubCobaltCorePatch
{
    /// <summary>
    /// MonoGame opens a desktop window of 800x480 and follows the resize messages SDL sends. On Android the window is
    /// the whole screen whatever size it's given, and the message about the first size arrives after the game has
    /// asked for another, so the game was drawn small in a corner. Here the game's own choice counts. A game with a
    /// window that may be resized gets the screen's size; any other size is scaled up to the screen by Android.
    /// </summary>
    public static class ScreenSize
    {
        private const BindingFlags Any = BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance;

        private const uint FullscreenDesktop = 0x1001;

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)] private delegate void SetSize(IntPtr window, int w, int h);
        [UnmanagedFunctionPointer(CallingConvention.Cdecl)] private delegate void GetSize(IntPtr window, out int w, out int h);
        [UnmanagedFunctionPointer(CallingConvention.Cdecl)] private delegate int SetFullscreen(IntPtr window, uint flags);
        [UnmanagedFunctionPointer(CallingConvention.Cdecl)] private delegate int GetInfo(IntPtr window, byte[] info);
        [UnmanagedFunctionPointer(CallingConvention.Cdecl)] private delegate int WindowInt(IntPtr window);
        [UnmanagedFunctionPointer(CallingConvention.Cdecl)] private delegate int SetGeometry(IntPtr window, int w, int h, int format);

        private static SetSize _setSize = null!;
        private static GetSize _getSize = null!;
        private static SetFullscreen _setFullscreen = null!;
        private static GetInfo _getInfo = null!;
        private static WindowInt _format = null!, _width = null!, _height = null!;
        private static SetGeometry _setGeometry = null!;

        /// <summary>The screen, read before anything is scaled.</summary>
        private static int _screenW, _screenH;
        private static bool _busy;
        private static string _last = "";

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
                var window = mg.GetType("Microsoft.Xna.Framework.SdlGameWindow");
                var end = window?.GetMethod("EndScreenDeviceChange", Any, null, new[] { typeof(string), typeof(int), typeof(int) }, null);
                var resize = window?.GetMethod("ClientResize", Any, null, new[] { typeof(int), typeof(int) }, null);
                if (end == null || resize == null)
                {
                    Console.WriteLine("[PortHub] MonoGame window not found; its size is left alone");
                    return;
                }
                var sdl = NativeLibrary.Load("libSDL2.so");
                var android = NativeLibrary.Load("libandroid.so");
                _setSize = Get<SetSize>(sdl, "SDL_SetWindowSize");
                _getSize = Get<GetSize>(sdl, "SDL_GetWindowSize");
                _setFullscreen = Get<SetFullscreen>(sdl, "SDL_SetWindowFullscreen");
                _getInfo = Get<GetInfo>(sdl, "SDL_GetWindowWMInfo");
                _format = Get<WindowInt>(android, "ANativeWindow_getFormat");
                _width = Get<WindowInt>(android, "ANativeWindow_getWidth");
                _height = Get<WindowInt>(android, "ANativeWindow_getHeight");
                _setGeometry = Get<SetGeometry>(android, "ANativeWindow_setBuffersGeometry");
                var harmony = new Harmony("dev.porthub.screensize");
                harmony.Patch(end, postfix: new HarmonyMethod(typeof(ScreenSize), nameof(EndScreenDeviceChange_Postfix)));
                harmony.Patch(resize, prefix: new HarmonyMethod(typeof(ScreenSize), nameof(ClientResize_Prefix)));
            }
            catch (Exception e)
            {
                Console.WriteLine("[PortHub] MonoGame window size patch failed: " + e);
            }
        }

        private static T Get<T>(IntPtr lib, string name) where T : Delegate =>
            Marshal.GetDelegateForFunctionPointer<T>(NativeLibrary.GetExport(lib, name));

        /// <summary>The game chose a size (or MonoGame its first one).</summary>
        public static void EndScreenDeviceChange_Postfix(object __instance, int clientWidth, int clientHeight) =>
            Fit(__instance, clientWidth, clientHeight);

        /// <summary>SDL reports a size: a leftover, or Android made a new surface after a pause. The game's size stays.</summary>
        public static bool ClientResize_Prefix(object __instance, ref int width, ref int height)
        {
            if (_busy) return true;
            try
            {
                var window = Native(__instance);
                if (window == IntPtr.Zero) return true;
                if (Resizable(__instance))
                {
                    Screen(window);
                    width = _screenW;
                    height = _screenH;
                    Match(__instance, window, width, height);
                    return true;
                }
                var size = Chosen(__instance);
                if (size == null) return true;
                Match(__instance, window, size.Value.w, size.Value.h);
                return false;
            }
            catch (Exception e)
            {
                Console.WriteLine("[PortHub] window size: " + e.Message);
                return true;
            }
        }

        private static void Fit(object gameWindow, int w, int h)
        {
            if (w <= 0 || h <= 0) return;
            try
            {
                var window = Native(gameWindow);
                if (window != IntPtr.Zero) Match(gameWindow, window, w, h);
            }
            catch (Exception e)
            {
                Console.WriteLine("[PortHub] window size: " + e.Message);
            }
        }

        /// <summary>Gives SDL's window (which touches and the mouse are measured in) and Android's buffers the game's size.</summary>
        private static void Match(object gameWindow, IntPtr window, int w, int h)
        {
            Screen(window);
            var handle = Handle(gameWindow);
            _busy = true;
            int sw, sh;
            try
            {
                _getSize(handle, out sw, out sh);
                if (sw != w || sh != h)
                {
                    // SDL keeps a full-screen window's size; full screen is also what hides Android's bars.
                    _setFullscreen(handle, 0);
                    _setSize(handle, w, h);
                    _setFullscreen(handle, FullscreenDesktop);
                    _getSize(handle, out sw, out sh);
                }
            }
            finally
            {
                _busy = false;
            }
            _setGeometry(window, w, h, _format(window));
            var now = $"{w}x{h} on a {_screenW}x{_screenH} screen, window {sw}x{sh}";
            if (now != _last) Console.WriteLine("[PortHub] game size " + now);
            _last = now;
        }

        private static void Screen(IntPtr window)
        {
            if (_screenW > 0) return;
            _screenW = _width(window);
            _screenH = _height(window);
        }

        private static IntPtr Handle(object gameWindow) =>
            (IntPtr)gameWindow.GetType().GetProperty("Handle", Any)!.GetValue(gameWindow)!;

        /// <summary>SDL_SysWMinfo: the version asked for (2.0.0), the system, then the window.</summary>
        private static IntPtr Native(object gameWindow)
        {
            var info = new byte[8 + 64];
            info[0] = 2;
            return _getInfo(Handle(gameWindow), info) == 0 ? IntPtr.Zero : (IntPtr)BitConverter.ToInt64(info, 8);
        }

        private static bool Resizable(object gameWindow) =>
            gameWindow.GetType().GetProperty("AllowUserResizing", Any)?.GetValue(gameWindow) is true;

        /// <summary>The size of the game's picture.</summary>
        private static (int w, int h)? Chosen(object gameWindow)
        {
            var game = gameWindow.GetType().GetField("_game", Any)?.GetValue(gameWindow);
            var device = game?.GetType().GetProperty("GraphicsDevice", Any)?.GetValue(game);
            var pp = device?.GetType().GetProperty("PresentationParameters", Any)?.GetValue(device);
            if (pp == null) return null;
            var w = (int)pp.GetType().GetProperty("BackBufferWidth")!.GetValue(pp)!;
            var h = (int)pp.GetType().GetProperty("BackBufferHeight")!.GetValue(pp)!;
            return w > 0 && h > 0 ? (w, h) : null;
        }
    }
}
