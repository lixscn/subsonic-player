package com.lixscn.subsonicplayer.ui.pages;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.lixscn.subsonicplayer.MainActivity;
import com.lixscn.subsonicplayer.core.Item;
import com.lixscn.subsonicplayer.core.Library;
import com.lixscn.subsonicplayer.ui.ItemAdapter;
import com.lixscn.subsonicplayer.ui.Page;
import com.lixscn.subsonicplayer.ui.Pages;
import com.lixscn.subsonicplayer.ui.Theme;
import com.lixscn.subsonicplayer.ui.Ui;

import java.util.ArrayList;
import java.util.List;

/**
 * 互联网电台页：列出服务端配置的电台（getInternetRadioStations），
 * 点击直接用系统播放链路（BASS）拉电台自己的流地址播放；支持新增/编辑/删除。
 *
 * <p>服务端限制：非管理员账号访问该端点可能返回 403，deleteInternetRadioStation 在部分实现上
 * 返回 404 —— 这些失败都只提示、不崩（{@link Library.Done#fail}）。
 *
 * <p>电台是直连流：{@link Item#streamUrl} 非空，Player 会跳过 scrobble / 缓存 / 预取。
 */
public class RadioPage extends SimpleListPage {

    @Override
    public String title() {
        return "电台";
    }

    @Override
    protected String emptyText() {
        return "还没有电台";
    }

    @Override
    protected String emptyHint() {
        return "点下方「添加电台」填一个流地址，或到服务端网页版配置";
    }

    @Override
    protected View headerView() {
        Theme.Colors c = Ui.colors(act);
        LinearLayout header = Ui.column(act);
        Ui.pad(header, act, 16, 10, 16, 6);

        TextView add = Ui.text(act, "＋ 添加电台", 14, c.accentText);
        add.setGravity(Gravity.CENTER);
        add.setPadding(0, Ui.dp(act, 11), 0, Ui.dp(act, 11));
        add.setBackground(Ui.rect(c.accent, Ui.dp(act, 12)));
        header.addView(add, Ui.lpMatchWrap());
        add.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stationDialog(null);
            }
        });

        TextView hint = Ui.text(act, "流地址支持 Icecast/Shoutcast 等（http/https 直链）", 11.5f, c.textFaint);
        hint.setPadding(0, Ui.dp(act, 8), 0, 0);
        header.addView(hint, Ui.lpMatchWrap());
        return header;
    }

    @Override
    protected void load() {
        final int gen = generation;
        lib.radioStations(new Library.Done<List<Item>>() {
            @Override
            public void ok(List<Item> value) {
                if (stale(gen)) return;
                items.clear();
                if (value != null) items.addAll(value);
                adapter.notifyDataSetChanged();
                if (items.isEmpty()) {
                    showEmpty(emptyText(), emptyHint(), "添加电台", new Runnable() {
                        @Override
                        public void run() {
                            stationDialog(null);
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
                playStation(item);
            }

            @Override
            public void onItemMore(Item item, int position, View anchor) {
                stationMenu(item);
            }
        };
    }

    // ---------------- 播放 ----------------

    private void playStation(Item station) {
        if (station == null || station.streamUrl == null || station.streamUrl.length() == 0) {
            act.toast("这个电台没有流地址");
            return;
        }
        Item r = Item.radio();
        r.id = station.id == null ? "" : station.id;
        r.title = station.title;
        r.streamUrl = station.streamUrl;
        r.homepageUrl = station.homepageUrl;
        r.subtitle = station.title;   // 播放页/迷你条显示的副标题
        List<Item> one = new ArrayList<Item>();
        one.add(r);
        act.playNow(one, 0);
    }

    // ---------------- 电台菜单 ----------------

    private void stationMenu(final Item station) {
        String[] items = {"播放", "编辑", "删除", "复制流地址"};
        Ui.dialog(act)
                .setTitle(station.title == null ? "电台" : station.title)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        d.dismiss();
                        if (which == 0) playStation(station);
                        else if (which == 1) stationDialog(station);
                        else if (which == 2) confirmDelete(station);
                        else if (which == 3) com.lixscn.subsonicplayer.ui.Menus.copy(act, station.streamUrl);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDelete(final Item station) {
        Ui.confirm(act, "删除电台", "确定删除「" + station.title + "」？", "删除", new Runnable() {
            @Override
            public void run() {
                lib.deleteRadioStation(station.id, new Library.Done<Boolean>() {
                    @Override
                    public void ok(Boolean value) {
                        act.toast("已删除");
                        reload();
                    }

                    @Override
                    public void fail(String message) {
                        // 服务端可能返回 404/403：只提示
                        act.toast(message);
                    }
                });
            }
        });
    }

    // ---------------- 新增 / 编辑 ----------------

    /** 新增（existing=null）或编辑电台表单 */
    private void stationDialog(final Item existing) {
        Theme.Colors c = Ui.colors(act);
        final LinearLayout form = Ui.column(act);
        Ui.pad(form, act, 20, 6, 20, 0);

        final EditText name = field(form, "电台名称", existing == null ? "" : existing.title, c,
                InputType.TYPE_CLASS_TEXT);
        final EditText stream = field(form, "流地址，如 http://host:8000/stream", existing == null ? "" : existing.streamUrl,
                c, InputType.TYPE_TEXT_VARIATION_URI);
        final EditText home = field(form, "官网地址（可空）", existing == null ? "" : existing.homepageUrl, c,
                InputType.TYPE_TEXT_VARIATION_URI);

        Ui.dialog(act)
                .setTitle(existing == null ? "添加电台" : "编辑电台")
                .setView(form)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String nm = name.getText().toString().trim();
                        String url = stream.getText().toString().trim();
                        String hp = home.getText().toString().trim();
                        if (nm.length() == 0 || url.length() == 0) {
                            act.toast("名称与流地址都不能为空");
                            return;
                        }
                        Library.Done<Boolean> done = new Library.Done<Boolean>() {
                            @Override
                            public void ok(Boolean value) {
                                act.toast(existing == null ? "已添加电台" : "已保存");
                                reload();
                            }

                            @Override
                            public void fail(String message) {
                                // 创建/更新可能 403（非管理员）：只提示
                                act.toast(message);
                            }
                        };
                        if (existing == null) lib.createRadioStation(nm, url, hp, done);
                        else lib.updateRadioStation(existing.id, nm, url, hp, done);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private EditText field(LinearLayout parent, String hint, String value, Theme.Colors c, int inputType) {
        EditText et = new EditText(act);
        et.setHint(hint);
        et.setText(value == null ? "" : value);
        et.setTextSize(14);
        et.setTextColor(c.text);
        et.setHintTextColor(c.textFaint);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setBackground(Ui.rect(c.surfaceAlt, Ui.dp(act, 8), c.border, Ui.dp(act, 1)));
        et.setPadding(Ui.dp(act, 12), Ui.dp(act, 10), Ui.dp(act, 12), Ui.dp(act, 10));
        LinearLayout.LayoutParams lp = Ui.lpMatchWrap();
        lp.topMargin = Ui.dp(act, 10);
        parent.addView(et, lp);
        return et;
    }
}
