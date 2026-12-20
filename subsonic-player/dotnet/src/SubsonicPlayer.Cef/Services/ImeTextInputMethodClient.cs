using System;
using Avalonia;
using Avalonia.Input.TextInput;
using Xilium.CefGlue;

namespace SubsonicPlayer.Services;

/// <summary>
/// 把 Avalonia 输入的 IME 组合（中文/日文/韩文输入法）转发到 CEF OSR 的浏览器 host。
/// CefGlue.Avalonia 默认 <b>没有</b> 实现 IME client，Avalonia 因此从不把组合事件路由给 CEF，
/// 导致搜索框里用不了输入法（只能打英语/数字）。这里按 Avalonia 文档的方式：
/// 当一个 TextInputMethodClient 被 SetClient 挂到顶层后，Avalonia 的 Windows
/// TSF 输入法会被激活，组合文本走 <c>SetPreeditText</c>，提交文本走控件自身的 <c>TextInput</c> 事件。
/// </summary>
internal sealed class ImeTextInputMethodClient : TextInputMethodClient
{
    private readonly Func<CefBrowserHost?> _getHost;
    private readonly Visual _textViewVisual;
    private readonly Func<Rect> _cursorRect;

    /// <summary>上一次组合文本的长度。用于 ImeSetComposition 的 replacementRange：
    /// 新组合应为 (0,0)，更新组合才是"替换上一次的组合范围"。
    /// 传错会把光标前已提交的文字一起替换掉（表现为"只能输入一个字"）。</summary>
    private int _compositionLength;

    /// <summary>组合刚结束、正在等待 <c>TextInput</c> 提交（此时应走 ImeCommitText，而不是基类的 char 事件）。</summary>
    public bool PendingCommit { get; private set; }

    public ImeTextInputMethodClient(Func<CefBrowserHost?> getHost, Visual textViewVisual, Func<Rect> cursorRect)
    {
        _getHost = getHost;
        _textViewVisual = textViewVisual;
        _cursorRect = cursorRect;
    }

    public override bool SupportsPreedit => true;

    public override bool SupportsSurroundingText => false;

    public override string SurroundingText => string.Empty;

    public override Visual TextViewVisual => _textViewVisual;

    /// <summary>候选词窗口位置：取最近一次点击位置（近似输入光标），避免固定飘在窗口左上角。</summary>
    public override Rect CursorRectangle => _cursorRect();

    public override TextSelection Selection { get; set; }

    public override void SetPreeditText(string? preeditText)
    {
        SetComposition(preeditText);
    }

    public override void SetPreeditText(string? preeditText, int? cursorOffset)
    {
        SetComposition(preeditText);
    }

    /// <summary>
    /// 用 CEF 官方 ImeCommitText 提交：完成当前组合、把组合文本替换为提交的中文，
    /// 光标落在插入文本末尾。这样不再走基类的 char 键事件（避免光标乱跳/重复插入）。
    /// </summary>
    public void Commit(string text)
    {
        var host = _getHost();
        PendingCommit = false;
        _compositionLength = 0;
        if (host is null || string.IsNullOrEmpty(text))
            return;
        try
        {
            // 与 CEF 官方示例一致：Windows 下用 InvalidRange（组合节点由 Blink 维护）。
            host.ImeCommitText(text, new CefRange(-1, -1), 0);
        }
        catch
        {
            // 提交失败不抛：调用方会回退到基类 char 事件
        }
    }

    private void SetComposition(string? preeditText)
    {
        var host = _getHost();
        if (host is null)
        {
            _compositionLength = 0;
            return;
        }

        if (string.IsNullOrEmpty(preeditText))
        {
            if (_compositionLength > 0)
            {
                // 组合结束：Avalonia 紧接着会 raise TextInput（提交），或什么都不做（Esc 取消）。
                // 先不 cancel —— 提交要用 ImeCommitText 完成当前组合；
                // 若下一个事件循环仍没有提交，再取消（处理 Esc）。
                PendingCommit = true;
                var hostRef = host;
                Avalonia.Threading.Dispatcher.UIThread.Post(() =>
                {
                    if (!PendingCommit)
                        return;
                    PendingCommit = false;
                    _compositionLength = 0;
                    try { hostRef.ImeCancelComposition(); } catch { /* 忽略 */ }
                });
            }
            else
            {
                host.ImeCancelComposition();
            }
            return;
        }

        try
        {
            // 组合文本：整段下划线（Solid），让 CEF 聚焦输入框显示未确认文本。
            var textRange = new CefRange(0, preeditText.Length);
            var underline = new CefCompositionUnderline
            {
                Range = textRange,
                Thick = true,
                Style = CefCompositionUnderlineStyle.Solid,
                Color = new CefColor(0, 0, 0, 0), // 透明底，仅下划线
            };

            // ★ 对照 CEF 官方 osr_window_win.cc：replacementRange 必须传 InvalidRange。
            //   传 (0, 上次长度) 会被当成「文档里从 0 开始的绝对范围」，组合更新时把光标前
            //   已提交的文字一起替换/吞掉，光标就跳到最前面（"第二个字跑到前面"）。
            //   Windows 下组合节点由 CEF/Blink 自己维护，不需要我们给替换范围。
            var replacement = new CefRange(-1, -1);   // CEF 的 InvalidRange() = (-1,-1)
            // 光标放在组合文本末尾（不是全选）。
            var selection = new CefRange(preeditText.Length, preeditText.Length);

            host.ImeSetComposition(preeditText, 1, underline, replacement, selection);
            _compositionLength = preeditText.Length;
        }
        catch
        {
            // 下划线渲染是可选增强：即使 CefGlue 绑定对这个重载支持不佳，也不阻断后面 TextInput 的提交。
            _compositionLength = 0;
        }
    }

    protected override void RequestReset()
    {
        _compositionLength = 0;
        _getHost()?.ImeCancelComposition();
    }
}
