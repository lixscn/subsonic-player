package com.lixscn.subsonicplayer.ui.pages;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;

import com.lixscn.subsonicplayer.core.Item;
import com.lixscn.subsonicplayer.ui.ItemAdapter;
import com.lixscn.subsonicplayer.ui.Page;
import com.lixscn.subsonicplayer.ui.Theme;
import com.lixscn.subsonicplayer.ui.Ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 简单列表页基类：单页加载（不分页）+ 三态（加载中 / 失败可重试 / 空态）+ 可选 header。
 *
 * <p>给「电台」「在线」这类条目量不大、需要自定义行菜单的页面复用。
 * 长列表（专辑/歌曲）仍走 {@link com.lixscn.subsonicplayer.ui.ItemListPage} 的分页加载。
 *
 * <p>子类只实现 {@link #load()}、{@link #listener()}，可选覆盖 {@link #headerView()}、
 * {@link #emptyText()}、{@link #emptyHint()}。视图代次 {@code generation} 让
 * rebuild/onDestroy 之后到达的网络回调失效，避免脏数据打到新视图上。
 */
abstract class SimpleListPage extends Page {

    protected LinearLayout root;
    protected FrameLayout holder;
    protected final List<Item> items = new ArrayList<Item>();
    protected ListView listView;
    protected ItemAdapter adapter;
    /** 视图代次：rebuild/onDestroy 后自增，在途回调据此作废 */
    protected int generation;

    /** 子类实现：发起加载；成功调 {@link #showList()} / {@link #showEmpty}，失败调 {@link #showError} */
    protected abstract void load();

    /** 行点击 / 行尾「⋮」回调 */
    protected abstract ItemAdapter.Listener listener();

    /** 列表顶部 header（可为 null） */
    protected View headerView() {
        return null;
    }

    protected String emptyText() {
        return "这里还没有内容";
    }

    protected String emptyHint() {
        return "";
    }

    @Override
    protected View build() {
        generation++;
        Theme.Colors c = Ui.colors(act);
        root = Ui.column(act);
        root.setBackgroundColor(c.bg);
        holder = new FrameLayout(act);
        root.addView(holder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        listView = new ListView(act);
        listView.setDivider(null);
        listView.setDividerHeight(0);
        listView.setSelector(new android.graphics.drawable.ColorDrawable(0));
        listView.setPadding(0, Ui.dp(act, 4), 0, Ui.dp(act, 10));
        listView.setClipToPadding(false);
        listView.setVerticalScrollBarEnabled(false);
        View header = headerView();
        if (header != null) listView.addHeaderView(header, null, false);
        adapter = new ItemAdapter(act, items, ItemAdapter.MODE_LIST, listener());
        listView.setAdapter(adapter);
        watchPlaying(new Runnable() {
            @Override
            public void run() {
                if (adapter != null) adapter.notifyDataSetChanged();
            }
        });

        showLoading();
        load();
        return root;
    }

    /** 回调是否已过期 */
    protected boolean stale(int gen) {
        return gen != generation;
    }

    protected void showLoading() {
        if (holder == null) return;
        holder.removeAllViews();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        holder.addView(Ui.loading(act), lp);
    }

    protected void showError(String message) {
        if (holder == null) return;
        holder.removeAllViews();
        final String detail = message == null ? "未知错误" : message;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        holder.addView(Ui.message(act, "加载失败", detail, "重试", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                reload();
            }
        }), lp);
    }

    /** 空态（可带一个动作按钮，如「添加电台」） */
    protected void showEmpty(String title, String hint, String actionLabel, Runnable action) {
        if (holder == null) return;
        holder.removeAllViews();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        holder.addView(Ui.message(act, title, hint, actionLabel,
                action == null ? null : new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        action.run();
                    }
                }), lp);
    }

    protected void showList() {
        if (holder == null || listView == null) return;
        holder.removeAllViews();
        holder.addView(listView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** 重新加载（gen 自增，作废旧回调） */
    protected void reload() {
        generation++;
        showLoading();
        load();
    }

    @Override
    public void onDestroy() {
        generation++;
        unwatchPlaying();
        adapter = null;
    }
}
