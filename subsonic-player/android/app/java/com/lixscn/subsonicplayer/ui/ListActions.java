package com.lixscn.subsonicplayer.ui;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 歌曲列表顶部的批量操作条：「全部加入歌单 / 全部加入队列」。
 *
 * <p>和长按多选是两条互补路径：
 * <ul>
 *   <li>顶部按钮 = 一键把**当前列表里已加载的全部歌曲**加入（主流音乐 App 的「Add all」）；</li>
 *   <li>长按 = 进入多选，只加勾中的几首。</li>
 * </ul>
 * 两者都只在歌曲列表页出现（专辑/歌单/全部歌曲/收藏的歌曲 chip/搜索）。
 */
public final class ListActions {

    private ListActions() {
    }

    /**
     * @param onPlaylist 「全部加入歌单」
     * @param onQueue    「全部加入队列」
     */
    public static LinearLayout build(Context c, View.OnClickListener onPlaylist,
                                     View.OnClickListener onQueue) {
        Theme.Colors t = Ui.colors(c);
        LinearLayout row = Ui.row(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(row, c, 16, 2, 12, 8);

        TextView list = button(c, "全部加入歌单", t.accent, t);
        row.addView(list, Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        list.setOnClickListener(onPlaylist);

        TextView queue = button(c, "全部加入队列", t.textDim, t);
        LinearLayout.LayoutParams qlp = Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.leftMargin = Ui.dp(c, 8);
        row.addView(queue, qlp);
        queue.setOnClickListener(onQueue);
        return row;
    }

    private static TextView button(Context c, String label, int color, Theme.Colors t) {
        TextView tv = Ui.text(c, label, 12.5f, color);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(Ui.dp(c, 12), Ui.dp(c, 7), Ui.dp(c, 12), Ui.dp(c, 7));
        tv.setBackground(Ui.rect(t.surfaceAlt, Ui.dp(c, 15)));
        Ui.tappable(tv, c, color, 15f);
        return tv;
    }
}
