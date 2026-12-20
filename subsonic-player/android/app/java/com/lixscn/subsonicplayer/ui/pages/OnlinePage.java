package com.lixscn.subsonicplayer.ui.pages;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.lixscn.subsonicplayer.core.Item;
import com.lixscn.subsonicplayer.core.Library;
import com.lixscn.subsonicplayer.ui.ItemAdapter;
import com.lixscn.subsonicplayer.ui.Menus;
import com.lixscn.subsonicplayer.ui.Theme;
import com.lixscn.subsonicplayer.ui.Ui;

import java.util.List;

/**
 * 「在线」页：其他客户端/账号正在播放的曲目（getNowPlaying）。
 *
 * <p>服务端若不支持该端点会返回 404/空，页面给出可重试的失败态，不白屏。
 * 点某一行即在本机起播那首歌；行尾「⋮」走通用歌曲菜单。
 */
public class OnlinePage extends SimpleListPage {

    @Override
    public String title() {
        return "在线";
    }

    @Override
    protected String emptyText() {
        return "当前没有其他设备在播放";
    }

    @Override
    protected String emptyHint() {
        return "当其它客户端正在播放时，这里会显示它们";
    }

    @Override
    protected View headerView() {
        Theme.Colors c = Ui.colors(act);
        LinearLayout header = Ui.row(act);
        Ui.pad(header, act, 16, 12, 16, 6);

        TextView label = Ui.text(act, "其他客户端正在播放", 13, c.textDim);
        header.addView(label, Ui.lpWeight(1));

        TextView refresh = Ui.text(act, "刷新", 13.5f, c.accent);
        refresh.setPadding(Ui.dp(act, 10), Ui.dp(act, 4), Ui.dp(act, 4), Ui.dp(act, 4));
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                reload();
            }
        });
        Ui.tappable(refresh, act, c.accent);
        header.addView(refresh);
        return header;
    }

    @Override
    protected void load() {
        final int gen = generation;
        lib.nowPlaying(new Library.Done<List<Item>>() {
            @Override
            public void ok(List<Item> value) {
                if (stale(gen)) return;
                items.clear();
                if (value != null) items.addAll(value);
                adapter.notifyDataSetChanged();
                if (items.isEmpty()) showEmpty(emptyText(), emptyHint(), "刷新", new Runnable() {
                    @Override
                    public void run() {
                        reload();
                    }
                });
                else showList();
            }

            @Override
            public void fail(String message) {
                if (stale(gen)) return;
                showError(message);
            }
        });
    }

    @Override
    protected ItemAdapter.Listener listener() {
        return new ItemAdapter.Listener() {
            @Override
            public void onItemClick(Item item, int position) {
                if (item == null) return;
                java.util.ArrayList<Item> one = new java.util.ArrayList<Item>();
                one.add(item);
                act.playNow(one, 0);
            }

            @Override
            public void onItemMore(Item item, int position, View anchor) {
                Menus.song(act, item);
            }
        };
    }
}
