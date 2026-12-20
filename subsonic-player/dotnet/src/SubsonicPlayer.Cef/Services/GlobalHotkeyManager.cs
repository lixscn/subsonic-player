using System;
using System.Runtime.InteropServices;
using Avalonia.Controls;

#if WINDOWS
namespace SubsonicPlayer.Services;

/// <summary>全局快捷键（Win32 RegisterHotKey），应用在后台时也能响应。组合键由设置里的字符串决定，可自定义。</summary>
public class GlobalHotkeyManager
{
    private const int WM_HOTKEY = 0x0312;
    private const uint MOD_ALT = 0x0001;
    private const uint MOD_CONTROL = 0x0002;
    private const uint MOD_SHIFT = 0x0004;
    private const uint MOD_WIN = 0x0008;

    private const int HotkeyPlayPause = 1;
    private const int HotkeyNext = 2;
    private const int HotkeyPrevious = 3;

    [DllImport("user32.dll")]
    private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

    [DllImport("user32.dll")]
    private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

    private TopLevel? _topLevel;
    private Win32Properties.CustomWndProcHookCallback? _hook;

    public void Register(TopLevel topLevel)
    {
        var handle = topLevel.TryGetPlatformHandle();
        if (handle is null)
            return;

        _topLevel = topLevel;
        _hook = WndProc;
        Win32Properties.AddWndProcHookCallback(topLevel, _hook);
        ApplyHotkeys();
    }

    /// <summary>按当前设置重新注册快捷键（设置变更后调用）。</summary>
    public void ReRegister() => ApplyHotkeys();

    private void ApplyHotkeys()
    {
        if (_topLevel is null)
            return;
        var handle = _topLevel.TryGetPlatformHandle();
        if (handle is null)
            return;
        var hwnd = handle.Handle;

        UnregisterHotKey(hwnd, HotkeyPlayPause);
        UnregisterHotKey(hwnd, HotkeyNext);
        UnregisterHotKey(hwnd, HotkeyPrevious);

        var s = AppServices.Settings.Settings;
        TryRegister(hwnd, HotkeyPlayPause, s.HotkeyPlayPause);
        TryRegister(hwnd, HotkeyNext, s.HotkeyNext);
        TryRegister(hwnd, HotkeyPrevious, s.HotkeyPrevious);
    }

    private static void TryRegister(IntPtr hwnd, int id, string? spec)
    {
        if (string.IsNullOrWhiteSpace(spec))
            return;
        if (!TryParse(spec, out var mods, out var vk))
            return;
        RegisterHotKey(hwnd, id, mods, vk);
    }

    public void Unregister()
    {
        if (_topLevel is null)
            return;

        var handle = _topLevel.TryGetPlatformHandle();
        if (handle is not null)
        {
            UnregisterHotKey(handle.Handle, HotkeyPlayPause);
            UnregisterHotKey(handle.Handle, HotkeyNext);
            UnregisterHotKey(handle.Handle, HotkeyPrevious);
        }

        if (_hook is not null)
        {
            Win32Properties.RemoveWndProcHookCallback(_topLevel, _hook);
            _hook = null;
        }

        _topLevel = null;
    }

    private IntPtr WndProc(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == WM_HOTKEY)
        {
            switch (wParam.ToInt32())
            {
                case HotkeyPlayPause:
                    AppServices.Playback.PlayPauseCommand.Execute(null);
                    handled = true;
                    break;
                case HotkeyNext:
                    AppServices.Playback.NextCommand.Execute(null);
                    handled = true;
                    break;
                case HotkeyPrevious:
                    AppServices.Playback.PreviousCommand.Execute(null);
                    handled = true;
                    break;
            }
        }

        return IntPtr.Zero;
    }

    /// <summary>解析 "Ctrl+Alt+P" 这类组合键；必须至少一个修饰键 + 一个主键。</summary>
    public static bool TryParse(string spec, out uint mods, out uint vk)
    {
        mods = 0;
        vk = 0;
        if (string.IsNullOrWhiteSpace(spec))
            return false;

        uint m = 0;
        uint key = 0;
        foreach (var raw in spec.Split('+'))
        {
            var t = raw.Trim();
            if (t.Length == 0)
                continue;
            switch (t.ToLowerInvariant())
            {
                case "ctrl":
                case "control": m |= MOD_CONTROL; break;
                case "alt": m |= MOD_ALT; break;
                case "shift": m |= MOD_SHIFT; break;
                case "win":
                case "meta":
                case "super": m |= MOD_WIN; break;
                default:
                    if (!TryKey(t, out key)) return false;
                    break;
            }
        }

        if (m == 0 || key == 0)
            return false;
        mods = m;
        vk = key;
        return true;
    }

    private static bool TryKey(string t, out uint vk)
    {
        vk = 0;
        var s = t.ToUpperInvariant();
        if (s.Length == 1)
        {
            var c = s[0];
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))
            {
                vk = c;
                return true;
            }
        }
        switch (s)
        {
            case "SPACE": vk = 0x20; return true;
            case "LEFT": case "LEFTARROW": vk = 0x25; return true;
            case "UP": case "UPARROW": vk = 0x26; return true;
            case "RIGHT": case "RIGHTARROW": vk = 0x27; return true;
            case "DOWN": case "DOWNARROW": vk = 0x28; return true;
            case "ENTER": case "RETURN": vk = 0x0D; return true;
            case "TAB": vk = 0x09; return true;
            case "MEDIAPLAYPAUSE": vk = 0xB3; return true;
            case "MEDIANEXT": vk = 0xB0; return true;
            case "MEDIAPREV": vk = 0xB1; return true;
        }
        if (s.StartsWith("F") && int.TryParse(s.Substring(1), out var fn) && fn >= 1 && fn <= 12)
        {
            vk = (uint)(0x70 + fn - 1);
            return true;
        }
        return false;
    }
}
#endif
