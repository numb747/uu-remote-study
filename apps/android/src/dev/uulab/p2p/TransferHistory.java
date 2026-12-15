package dev.uulab.p2p;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 最近收发记录：P2p.configDir/android_history.json，最新在前，最多 50 条。
 * 界面（发送）和 P2PService（接收，界面关着也写）在同一进程，靠类锁串行；写入先写 .tmp 再改名，坏文件读成空表。
 * 字段与桌面端 records.go 的 xferRecord 对齐。都在后台线程调用。
 */
final class TransferHistory {
    static final int MAX = 50;
    static final String FILE = "android_history.json";

    static final class Entry {
        long at;
        String dir = "";      // send | recv
        String friend = "";
        String name = "";
        long size;
        double sec, mbps;
        String status = "";   // ok | fail | canceled | peer_canceled
        String link = "", via = "";
        String path = "";     // 接收：下载/P2P直传/...
        String reason = "", detail = "";

        JSONObject json() throws Exception {
            JSONObject o = new JSONObject();
            o.put("at", at).put("dir", dir).put("friend", friend).put("name", name).put("size", size)
                    .put("sec", sec).put("mbps", mbps).put("status", status).put("link", link).put("via", via)
                    .put("path", path).put("reason", reason).put("detail", detail);
            return o;
        }

        static Entry of(JSONObject o) {
            Entry e = new Entry();
            e.at = o.optLong("at");
            e.dir = o.optString("dir");
            e.friend = o.optString("friend");
            e.name = o.optString("name");
            e.size = o.optLong("size");
            e.sec = o.optDouble("sec", 0);
            e.mbps = o.optDouble("mbps", 0);
            e.status = o.optString("status");
            e.link = o.optString("link");
            e.via = o.optString("via");
            e.path = o.optString("path");
            e.reason = o.optString("reason");
            e.detail = o.optString("detail");
            return e;
        }

        boolean recv() {
            return "recv".equals(dir);
        }
    }

    private TransferHistory() {
    }

    static File file(Context c) {
        return new File(P2p.configDir(c), FILE);
    }

    static synchronized List<Entry> load(Context c) {
        List<Entry> out = new ArrayList<>();
        try {
            File f = file(c);
            if (!f.exists()) return out;
            JSONArray a = new JSONArray(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < a.length() && out.size() < MAX; i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) out.add(Entry.of(o));
            }
        } catch (Exception ignored) { // 坏文件当没有，下次写入覆盖
        }
        return out;
    }

    static synchronized void add(Context c, Entry e) {
        List<Entry> all = load(c);
        all.add(0, e);
        while (all.size() > MAX) all.remove(all.size() - 1);
        save(c, all);
    }

    static synchronized void clear(Context c) {
        save(c, new ArrayList<>());
    }

    private static void save(Context c, List<Entry> all) {
        try {
            JSONArray a = new JSONArray();
            for (Entry e : all) a.put(e.json());
            File f = file(c);
            File dir = f.getParentFile();
            if (dir != null) dir.mkdirs();
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream os = new FileOutputStream(tmp)) {
                os.write(a.toString().getBytes(StandardCharsets.UTF_8));
                os.getFD().sync();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 从机器行拼出一条记录（同 records.go 的 tracker）：@LINK / @PROGRESS / @REASON 先攒着，
     * 到 @DONE / @ERROR / @CANCELED 时吐出 Entry。只在见过 @LINK 或 @PROGRESS 之后才记失败 / 取消，
     * 免得把注册失败之类与传输无关的 @ERROR 记成一笔。
     */
    static final class Tracker {
        final String dir;
        String friend = "", name = "", link = "", via = "", reason = "", human = "", action = "";
        long total;
        boolean active;

        Tracker(String dir) {
            this.dir = dir;
        }

        void reset() {
            name = link = via = reason = human = action = "";
            total = 0;
            active = false;
        }

        Entry feed(String line) {
            String[] f = line.split(" ", 6);
            switch (f[0]) {
                case "@LINK":
                    if (f.length >= 2) link = f[1];
                    via = f.length >= 3 ? f[2] : "";
                    active = true;
                    return null;
                case "@PROGRESS":
                    if (f.length >= 6) {
                        name = f[5];
                        try {
                            total = Long.parseLong(f[3]);
                        } catch (Exception ignored) {
                        }
                    }
                    active = true;
                    return null;
                case "@REASON": {
                    String[] r = line.split(" ", 3);
                    if (r.length >= 2) reason = r[1];
                    String rest = r.length >= 3 ? r[2] : "";
                    int dot = rest.indexOf('。');
                    human = dot < 0 ? rest : rest.substring(0, dot);
                    action = dot < 0 ? "" : rest.substring(dot + 1);
                    return null;
                }
                case "@DONE": {
                    if (f.length < 6) return null;
                    Entry e = base("ok");
                    String[] tail = f[5].split("\t", 2);
                    File target = new File(tail[0]);
                    e.name = target.getName();
                    try {
                        e.size = Long.parseLong(f[2]);
                        e.sec = Double.parseDouble(f[3]);
                        e.mbps = Double.parseDouble(f[4]);
                    } catch (Exception ignored) {
                    }
                    if ("recv".equals(dir)) {
                        File parent = target.getParentFile();
                        if (parent != null) e.friend = parent.getName();
                        if (tail.length > 1) e.path = tail[1];
                    }
                    // 同一批的下一个文件还要接着用连接方式
                    name = "";
                    total = 0;
                    active = false;
                    reason = human = action = "";
                    return e;
                }
                case "@ERROR": {
                    String raw = line.length() > 7 ? line.substring(7) : "";
                    if (!active) {
                        reason = human = action = "";
                        return null;
                    }
                    Entry e = base("fail");
                    e.detail = human.isEmpty() ? raw : human + (action.isEmpty() ? "" : "：" + action) + "（" + raw + "）";
                    reset();
                    return e;
                }
                case "@CANCELED": {
                    if (!active) return null;
                    Entry e = base(line.startsWith("@CANCELED peer") ? "peer_canceled" : "canceled");
                    e.detail = f.length >= 3 ? line.substring(line.indexOf(' ', 11) + 1) : "";
                    reset();
                    return e;
                }
                default:
                    return null;
            }
        }

        private Entry base(String status) {
            Entry e = new Entry();
            e.at = System.currentTimeMillis();
            e.dir = dir;
            e.friend = friend;
            e.name = name;
            e.size = total;
            e.status = status;
            e.link = link;
            e.via = via;
            e.reason = reason;
            return e;
        }
    }
}
