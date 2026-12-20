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

import java.util.ArrayList;
import java.util.List;

/**
 * 歌单列表页：支持直接「新建歌单」（主流音乐 App 的 + 入口），
 * 行尾 ⋮ 仍是重命名 / 删除 / 播放。
 *
 * <p>新建成功后直接进入新歌单，用户可以马上用「全部加入歌单」或长按多选往里加歌。
 */
public class PlaylistsPage extends SimpleListPage {

    @Override
    public String title() {
        return "歌单";
    }

    @Override
    protected String emptyText() {
        return "还没有歌单";
    }

    @Override
    protected String emptyHint() {
        return "点下面「新建歌单」，或在任意歌曲的「⋮」里添加到歌单";
    }

    @Override
    protected View headerView() {
        Theme.Colors c = Ui.colors(act);
        LinearLayout header = Ui.column(act);
        Ui.pad(header, act, 16, 10, 16, 4);

        TextView add = Ui.text(act, "＋ 新建歌单", 14, c.accentText);
        add.setGravity(Gravity.CENTER);
        add.setPadding(0, Ui.dp(act, 11), 0, Ui.dp(act, 11));
        add.setBackground(Ui.rect(c.accent, Ui.dp(act, 12)));
        header.addView(add, Ui.lpMatchWrap());
        add.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                newPlaylist();
            }
        });

        TextView hint = Ui.text(act, "也可以在歌曲「⋮」里选「添加到歌单」，或长按歌曲多选批量添加",
                11.5f, c.textFaint);
        hint.setPadding(0, Ui.dp(act, 8), 0, 0);
        header.addView(hint, Ui.lpMatchWrap());
        return header;
    }

    @Override
    protected void load() {
        final int gen = generation;
        lib.playlists(new Library.Done<List<Item>>() {
            @Override
            public void ok(List<Item> value) {
                if (stale(gen)) return;
                items.clear();
                if (value != null) items.addAll(value);
                adapter.notifyDataSetChanged();
                if (items.isEmpty()) {
                    showEmpty(emptyText(), emptyHint(), "新建歌单", new Runnable() {
                        @Override
                        public void run() {
                            newPlaylist();
                        }
                    });
                } else {
                    showList();
                }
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
                act.openPlaylist(item.id, item.title);
            }

            @Override
            public void onItemMore(Item item, int position, View anchor) {
                Menus.playlist(act, item);
            }
        };
    }

    private void newPlaylist() {
        Ui.input(act, "新建歌单", "歌单名称", "", new Ui.OnInput() {
            @Override
            public void onInput(String text) {
                final String name = text == null ? "" : text.trim();
                if (name.length() == 0) return;
                lib.createPlaylist(name, new ArrayList<String>(), new Library.Done<Item>() {
                    @Override
                    public void ok(Item value) {
                        act.toast("已创建歌单「" + (value == null || value.title == null
                                ? name : value.title) + "」");
                        reload();
                        // 直接进入新歌单，接着就能加歌（Spotify/Apple Music 同样流程）
                        if (value != null && value.id != null && value.id.length() > 0) {
                            act.openPlaylist(value.id, value.title);
                        }
                    }

                    @Override
                    public void fail(String message) {
                        act.toast(message);
                    }
                });
            }
        });
    }
}
