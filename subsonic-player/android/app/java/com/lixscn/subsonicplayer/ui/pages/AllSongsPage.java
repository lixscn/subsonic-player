package com.lixscn.subsonicplayer.ui.pages;

import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import com.lixscn.subsonicplayer.MainActivity;
import com.lixscn.subsonicplayer.core.Item;
import com.lixscn.subsonicplayer.core.Library;
import com.lixscn.subsonicplayer.ui.ItemAdapter;
import com.lixscn.subsonicplayer.ui.ListActions;
import com.lixscn.subsonicplayer.ui.Menus;
import com.lixscn.subsonicplayer.ui.Page;
import com.lixscn.subsonicplayer.ui.Theme;
import com.lixscn.subsonicplayer.ui.Ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 全部歌曲页。
 *
 * 本服务端没有「所有歌曲」端点，只能按专辑展开；这里做成**渐进式加载**：
 * 后台按专辑分页取曲目，取到一批就立即插入列表，用户可以边看边滚，
 * 页尾显示「已加载 N / M 张专辑」的进度。
 */
public class AllSongsPage extends Page {

    private final List<Item> items = new ArrayList<Item>();
    private ItemAdapter adapter;
    private ListView list;
    private LinearLayout footer;
    private TextView footerText;
    private TextView headerText;
    private Library.Task task;
    private LinearLayout actionsBar;

    private final MainActivity.SelectionActions selectionActions =
            new MainActivity.SelectionActions() {
                @Override
                public void onSelectionAddToPlaylist() {
                    if (adapter == null) return;
                    final List<Item> sel = adapter.selectedItems();
                    if (sel.isEmpty()) {
                        act.toast("先点选歌曲");
                        return;
                    }
                    Menus.addToPlaylist(act, sel, new Runnable() {
                        @Override
                        public void run() {
                            exitSelection();
                        }
                    });
                }

                @Override
                public void onSelectionAddToQueue() {
                    if (adapter == null) return;
                    List<Item> sel = adapter.selectedItems();
                    if (sel.isEmpty()) {
                        act.toast("先点选歌曲");
                        return;
                    }
                    player.append(sel);
                    act.toast("已加入播放队列 " + sel.size() + " 首");
                    exitSelection();
                }

                @Override
                public void onSelectionCancel() {
                    exitSelection();
                }
            };

    @Override
    public String title() {
        return "全部歌曲";
    }

    @Override
    protected View build() {
        Theme.Colors c = Ui.colors(act);
        LinearLayout root = Ui.column(act);
        root.setBackgroundColor(c.bg);

        headerText = Ui.text(act, "正在读取专辑列表…", 12, c.textDim);
        headerText.setPadding(Ui.dp(act, 16), Ui.dp(act, 6), Ui.dp(act, 16), Ui.dp(act, 8));
        root.addView(headerText);

        actionsBar = ListActions.build(act, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                List<Item> songs = Menus.songsOnly(items);
                if (songs.isEmpty()) act.toast("还没有加载到歌曲");
                else Menus.addToPlaylist(act, songs);
            }
        }, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                List<Item> songs = Menus.songsOnly(items);
                if (songs.isEmpty()) act.toast("还没有加载到歌曲");
                else {
                    player.append(songs);
                    act.toast("已加入播放队列 " + songs.size() + " 首");
                }
            }
        });
        actionsBar.setVisibility(View.GONE);
        root.addView(actionsBar);

        ListView lv = new ListView(act);
        list = lv;
        lv.setDivider(null);
        lv.setDividerHeight(0);
        lv.setSelector(new android.graphics.drawable.ColorDrawable(0));
        lv.setPadding(0, 0, 0, Ui.dp(act, 8));
        lv.setClipToPadding(false);
        lv.setVerticalScrollBarEnabled(false);
        adapter = new ItemAdapter(act, items, ItemAdapter.MODE_LIST, new ItemAdapter.Listener() {
            @Override
            public void onItemClick(Item item, int position) {
                act.playNow(items, position);
            }

            @Override
            public void onItemMore(Item item, int position, View anchor) {
                Menus.song(act, item, items, "全部歌曲");
            }

            @Override
            public boolean onItemLongPress(Item item, int position) {
                if (item == null || item.kind != Item.SONG) return false;
                enterSelection(item);
                return true;
            }

            @Override
            public void onSelectionChanged(int count) {
                if (count <= 0) act.hideSelectionBar();
                else act.showSelectionBar(count, selectionActions);
            }
        });
        lv.setAdapter(adapter);
        // 自动切歌时刷新「正在播放」高亮
        watchPlaying(new Runnable() {
            @Override
            public void run() {
                if (adapter == null) return;
                adapter.notifyDataSetChanged();
                if (isShown() && !adapter.isSelectionMode()) {
                    resetFollowPlaying();
                    followPlaying(list, items, 0, true);
                }
            }
        });
        lv.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
                if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) {
                    markUserScrolled();
                }
            }

            @Override
            public void onScroll(AbsListView view, int firstVisibleItem, int visibleItemCount,
                                 int totalItemCount) {
            }
        });

        footer = Ui.row(act);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(0, Ui.dp(act, 18), 0, Ui.dp(act, 28));
        footerText = Ui.text(act, "加载中…", 13, c.textFaint);
        footer.addView(footerText);
        lv.addFooterView(footer, null, false);

        root.addView(lv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        startLoading();
        return root;
    }

    private void startLoading() {
        task = lib.loadAllSongs(new Library.SongStream() {
            @Override
            public void onBatch(List<Item> songs, int loadedAlbums, int totalAlbums) {
                items.addAll(songs);
                adapter.notifyDataSetChanged();
                updateActionsBar();
                if (isShown()) followPlaying(list, items, 0, false);
                updateHeader(loadedAlbums, totalAlbums);
            }

            @Override
            public void onDone(int totalSongs) {
                footerText.setText("— 共 " + totalSongs + " 首 —");
                headerText.setText("共 " + totalSongs + " 首歌曲");
            }

            @Override
            public void onError(String message) {
                footerText.setText("加载中断：" + message);
            }
        });
    }

    private void updateHeader(int loadedAlbums, int totalAlbums) {
        if (totalAlbums > 0) {
            headerText.setText("已展开 " + loadedAlbums + " / " + totalAlbums + " 张专辑 · 已加载 "
                    + items.size() + " 首");
        } else {
            headerText.setText("已展开 " + loadedAlbums + " 张专辑 · 已加载 " + items.size() + " 首");
        }
        footerText.setText("继续加载中…");
    }

    @Override
    public void onResume() {
        if (adapter != null && !adapter.isSelectionMode()) {
            resetFollowPlaying();
            followPlaying(list, items, 0, true);
        }
    }

    @Override
    public void onDestroy() {
        unwatchPlaying();
        if (adapter != null && adapter.isSelectionMode()) act.hideSelectionBar();
        if (task != null) task.cancel();
    }

    // ---------------- 多选 ----------------

    private void updateActionsBar() {
        if (actionsBar != null) {
            actionsBar.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void enterSelection(Item first) {
        if (adapter == null) return;
        adapter.setSelectionMode(true);
        adapter.toggleSelection(first);
        adapter.notifyDataSetChanged();
        act.showSelectionBar(adapter.selectedCount(), selectionActions);
    }

    private void exitSelection() {
        if (adapter != null) {
            adapter.setSelectionMode(false);
            adapter.notifyDataSetChanged();
        }
        act.hideSelectionBar();
    }
}
