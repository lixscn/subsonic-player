using Avalonia.Controls;
using Avalonia.Input;
using Avalonia.Input.TextInput;
using Xilium.CefGlue;
using Xilium.CefGlue.Avalonia;

namespace SubsonicPlayer.Services;

/// <summary>
/// 继承 <see cref="AvaloniaCefBrowser"/> 的 IME 版本。
///
/// <para>★ 根因与修法（2026-11 纠正）：Avalonia 的 <c>TextInputMethodManager</c> 在焦点变化时
/// **自己会 raise** <see cref="InputElement.TextInputMethodClientRequestedEvent"/>，然后读取
/// <c>e.Client</c> 并交给平台输入法（Windows TSF）。因此控件需要做的是**处理这个事件并设置
/// <c>e.Client</c>**。</para>
///
/// <para>之前的实现是在 <c>OnGotFocus</c> 里手动 `RaiseEvent(...)`（且没有人处理）——等于什么都没发生，
/// 所以输入法从未被激活，搜索框只能打英文/数字。这里改为订阅事件、设置 client。</para>
///
/// <para>组合文本走 <see cref="ImeTextInputMethodClient.SetPreeditText"/> → CEF 的
/// <c>ImeSetComposition</c>；提交文本由基类把 <c>TextInput</c> 转成 char 事件发给 CEF。</para>
/// </summary>
public sealed class ImeAvaloniaCefBrowser : AvaloniaCefBrowser
{
    private readonly ImeTextInputMethodClient _imeClient;
    private Avalonia.Point _lastPointer;
    private static bool _logged;

    public ImeAvaloniaCefBrowser() : base(null)
    {
        // UnderlyingBrowser 是 protected（子类可访问）；浏览器未初始化时为空，故用懒求值。
        _imeClient = new ImeTextInputMethodClient(
            () => UnderlyingBrowser?.GetHost(),
            this,
            () => new Avalonia.Rect(_lastPointer.X - 2, _lastPointer.Y - 2, 4, 24));
        Focusable = true;

        // 记录点击位置（在基类的 PointerPressed/Focus 处理之前执行），用作候选词窗口位置。
        PointerPressed += (_, e) =>
        {
            try { _lastPointer = e.GetPosition(this); } catch { /* 忽略 */ }
        };

        // Avalonia 在控件获得焦点时 raise 这个事件；我们只需把 client 填进去。
        AddHandler(TextInputMethodClientRequestedEvent, OnImeClientRequested);
    }

    private void OnImeClientRequested(object? sender, TextInputMethodClientRequestedEventArgs e)
    {
        e.Client = _imeClient;
        if (!_logged)
        {
            _logged = true;
            AppLog.Write("ime.log", "TextInputMethodClientRequested handled -> IME client registered");
        }
    }

    /// <summary>
    /// 输入法提交时走 CEF 的 ImeCommitText（替换当前组合、正确移动光标），
    /// 不再让基类发 char 键事件（那是光标乱跳/第二个字插到前面的来源）。
    /// </summary>
    protected override void OnTextInput(TextInputEventArgs e)
    {
        if (_imeClient.PendingCommit && !string.IsNullOrEmpty(e.Text))
        {
            _imeClient.Commit(e.Text);
            e.Handled = true;
            return;
        }
        base.OnTextInput(e);
    }
}
