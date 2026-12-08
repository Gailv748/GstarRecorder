package com.gstar.recorder;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public final class Prefs {
    private static final String P = "gstar_prefs";

    private Prefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(P, Context.MODE_PRIVATE);
    }

    /** 数据版本号：界面据此判断列表是否真的变了，避免每次 onResume 全量重建 View。 */
    public static long filesVersion(Context c) { return sp(c).getLong("files_v", 0); }
    public static long anchorsVersion(Context c) { return sp(c).getLong("anchors_v", 0); }

    private static void bump(Context c, String key) {
        SharedPreferences p = sp(c);
        p.edit().putLong(key, p.getLong(key, 0) + 1).apply();
    }

    public static String getCookie(Context c) { return sp(c).getString("cookie", ""); }
    public static void setCookie(Context c, String v) { sp(c).edit().putString("cookie", v).apply(); }

    public static int getQn(Context c) { return sp(c).getInt("qn", 10000); }
    public static void setQn(Context c, int v) { sp(c).edit().putInt("qn", v).apply(); }

    /** 界面主题索引：0=支付宝蓝，其它见 ThemeManager.NAMES。 */
    public static int getTheme(Context c) { return sp(c).getInt("theme", 0); }
    public static void setTheme(Context c, int v) { sp(c).edit().putInt("theme", v).apply(); }

    public static String getCodec(Context c) { return sp(c).getString("codec", "0"); }
    public static void setCodec(Context c, String v) { sp(c).edit().putString("codec", v).apply(); }

    public static String getRoom(Context c) { return sp(c).getString("room", ""); }
    public static void setRoom(Context c, String v) { sp(c).edit().putString("room", v).apply(); }

    /** 当前平台："bili" 或 "douyin" */
    public static String getPlatform(Context c) { return sp(c).getString("platform", "bili"); }
    public static void setPlatform(Context c, String v) { sp(c).edit().putString("platform", v).apply(); }

    /** 抖音房间号（独立于 B站 房间号保存） */
    public static String getDyRoom(Context c) { return sp(c).getString("dy_room", ""); }
    public static void setDyRoom(Context c, String v) { sp(c).edit().putString("dy_room", v).apply(); }

    /** 直录流地址（当用户选择手动粘贴 FLV / m3u8 时用） */
    public static String getDirectUrl(Context c) { return sp(c).getString("direct_url", ""); }
    public static void setDirectUrl(Context c, String v) { sp(c).edit().putString("direct_url", v).apply(); }

    public static boolean isNoticeShown(Context c) { return sp(c).getBoolean("notice", false); }
    public static void setNoticeShown(Context c) { sp(c).edit().putBoolean("notice", true).apply(); }

    /* ---------------- 输出设置 ---------------- */

    /** 用户通过 SAF 选择的目录树 Uri；为空表示使用默认 Movies/Gstar录屏。 */
    public static String getSaveTree(Context c) { return sp(c).getString("save_tree", ""); }
    public static String getSaveLabel(Context c) { return sp(c).getString("save_label", ""); }
    public static void setSaveTree(Context c, String uri, String label) {
        sp(c).edit().putString("save_tree", uri).putString("save_label", label).apply();
    }
    public static void clearSaveTree(Context c) {
        sp(c).edit().remove("save_tree").remove("save_label").apply();
    }

    /** 录制完成自动生成 MP4（默认开启）。 */
    public static boolean mp4Enabled(Context c) { return sp(c).getBoolean("mp4", true); }
    public static void setMp4(Context c, boolean v) { sp(c).edit().putBoolean("mp4", v).apply(); }

    /** 生成 MP4 后是否保留原始 FLV / TS（默认不保留）。 */
    public static boolean keepSource(Context c) { return sp(c).getBoolean("keep_src", false); }
    public static void setKeepSource(Context c, boolean v) { sp(c).edit().putBoolean("keep_src", v).apply(); }

    public static final class Item {
        public String name = "";
        public String path = "";
        public String uri = "";
        public String quality = "";
        public long size;
        public long duration;
        public long time;

        public JSONObject to() {
            JSONObject o = new JSONObject();
            try {
                o.put("name", name); o.put("path", path); o.put("uri", uri);
                o.put("quality", quality); o.put("size", size);
                o.put("duration", duration); o.put("time", time);
            } catch (Exception ignored) {}
            return o;
        }

        public static Item from(JSONObject o) {
            Item it = new Item();
            it.name = o.optString("name", "");
            it.path = o.optString("path", "");
            it.uri = o.optString("uri", "");
            it.quality = o.optString("quality", "");
            it.size = o.optLong("size", 0);
            it.duration = o.optLong("duration", 0);
            it.time = o.optLong("time", 0);
            return it;
        }
    }

    public static List<Item> files(Context c) {
        List<Item> list = new ArrayList<Item>();
        try {
            JSONArray a = new JSONArray(sp(c).getString("files", "[]"));
            for (int i = 0; i < a.length(); i++) list.add(Item.from(a.optJSONObject(i)));
        } catch (Exception ignored) {}
        return list;
    }

    public static void addFile(Context c, Item it) {
        List<Item> list = files(c);
        list.add(0, it);
        if (list.size() > 60) list = list.subList(0, 60);
        JSONArray a = new JSONArray();
        for (Item x : list) a.put(x.to());
        sp(c).edit().putString("files", a.toString()).apply();
        bump(c, "files_v");
    }

    /** 录制过的主播（按平台 + 房间号去重，最近录制排最前） */
    public static final class Anchor {
        public String platform = "bili";
        public String room = "";
        public String uname = "";
        public String title = "";
        public String quality = "";
        public int qn = 10000;
        public String codec = "0";
        public long time;
        public int count = 1;

        public JSONObject to() {
            JSONObject o = new JSONObject();
            try {
                o.put("platform", platform); o.put("room", room);
                o.put("uname", uname); o.put("title", title);
                o.put("quality", quality); o.put("qn", qn);
                o.put("codec", codec); o.put("time", time); o.put("count", count);
            } catch (Exception ignored) {}
            return o;
        }

        public static Anchor from(JSONObject o) {
            Anchor a = new Anchor();
            a.platform = o.optString("platform", "bili");
            a.room = o.optString("room", "");
            a.uname = o.optString("uname", "");
            a.title = o.optString("title", "");
            a.quality = o.optString("quality", "");
            a.qn = o.optInt("qn", 10000);
            a.codec = o.optString("codec", "0");
            a.time = o.optLong("time", 0);
            a.count = o.optInt("count", 1);
            return a;
        }
    }

    public static List<Anchor> anchors(Context c) {
        List<Anchor> list = new ArrayList<Anchor>();
        try {
            JSONArray a = new JSONArray(sp(c).getString("anchors", "[]"));
            for (int i = 0; i < a.length(); i++) {
                Anchor x = Anchor.from(a.optJSONObject(i));
                if (x.room.length() > 0) list.add(x);
            }
        } catch (Exception ignored) {}
        return list;
    }

    private static void saveAnchors(Context c, List<Anchor> list) {
        JSONArray a = new JSONArray();
        for (Anchor x : list) a.put(x.to());
        sp(c).edit().putString("anchors", a.toString()).apply();
    }

    public static void addAnchor(Context c, Anchor fresh) {
        if (fresh == null || fresh.room.length() == 0) return;
        List<Anchor> list = anchors(c);
        Anchor hit = null;
        for (Anchor a : list) {
            if (a.platform.equals(fresh.platform) && a.room.equals(fresh.room)) { hit = a; break; }
        }
        if (hit != null) {
            hit.count++;
            hit.time = fresh.time;
            if (fresh.uname.length() > 0) hit.uname = fresh.uname;
            if (fresh.title.length() > 0) hit.title = fresh.title;
            if (fresh.quality.length() > 0) hit.quality = fresh.quality;
            hit.qn = fresh.qn;
            hit.codec = fresh.codec;
            list.remove(hit);
            list.add(0, hit);
        } else {
            list.add(0, fresh);
        }
        if (list.size() > 40) list = list.subList(0, 40);
        saveAnchors(c, list);
        bump(c, "anchors_v");
    }

    public static void removeAnchor(Context c, String platform, String room) {
        List<Anchor> list = anchors(c);
        for (int i = list.size() - 1; i >= 0; i--) {
            Anchor a = list.get(i);
            if (a.platform.equals(platform) && a.room.equals(room)) list.remove(i);
        }
        saveAnchors(c, list);
        bump(c, "anchors_v");
    }
}
