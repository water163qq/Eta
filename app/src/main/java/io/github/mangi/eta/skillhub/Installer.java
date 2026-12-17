package io.github.mangi.eta.skillhub;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Executes inside the KS Code host process (loaded by the Xposed module). */
public final class Installer {
    public static final String API = "https://api.skillhub.cn";
    public static final String UA = "EtaSkillHubStore/1.0 (Android)";
    public static final long MAX_SINGLE = 33554432L;
    public static final long MAX_TOTAL = 134217728L;
    public static final int MAX_ENTRIES = 2048;

    public static final class Result {
        public final boolean ok;
        public final String id;
        public final String message;
        public Result(boolean ok, String id, String message) {
            this.ok = ok; this.id = id; this.message = message;
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return ""; }
    }

    public static Result downloadAndInstall(Context ctx, String slug, String version, String apiName, String apiDesc) {
        File dir = new File(ctx.getCacheDir(), "skillhub");
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, "dl-" + System.nanoTime() + ".zip");
        try {
            String u = API + "/api/v1/download?slug=" + enc(slug);
            if (version != null && version.length() > 0) u += "&version=" + enc(version);
            downloadToFile(u, tmp, MAX_SINGLE);
            return installFromZipFile(ctx, tmp, slug, apiName, apiDesc);
        } catch (Exception e) {
            return new Result(false, null, "安装失败：" + friendly(e));
        } finally {
            try { tmp.delete(); } catch (Exception ignored) {}
        }
    }

    public static Result installFromUri(Context ctx, Uri uri, String apiName, String apiDesc) {
        File dir = new File(ctx.getCacheDir(), "skillhub");
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, "uri-" + System.nanoTime() + ".zip");
        try {
            InputStream in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) throw new IOException("无法读取 ZIP 文件");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[8192];
                long total = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_SINGLE) throw new IOException("ZIP 超过 32MB 限制");
                    fos.write(buf, 0, n);
                }
            } finally {
                try { fos.close(); } catch (Exception ignored) {}
                try { in.close(); } catch (Exception ignored) {}
            }
            return installFromZipFile(ctx, tmp, null, apiName, apiDesc);
        } catch (Exception e) {
            return new Result(false, null, "安装失败：" + friendly(e));
        } finally {
            try { tmp.delete(); } catch (Exception ignored) {}
        }
    }

    public static Result installFromZipFile(Context ctx, File zip, String slug, String apiName, String apiDesc) {
        File work = new File(ctx.getFilesDir(), "skillhub_work");
        if (!work.exists()) work.mkdirs();
        File stage = new File(work, "stage-" + System.nanoTime());
        File backup = null;
        File target = null;
        try {
            if (!stage.mkdirs()) throw new IOException("无法创建临时目录");
            extractZip(zip, stage);
            File root = findSkillRoot(stage);
            String md = readUtf8(new File(root, "SKILL.md"));
            Map<String, String> fm = parseFrontmatter(md);
            String rawName = fm.get("name");
            String desc = fm.get("description");
            if (desc == null || desc.trim().length() == 0) desc = apiDesc;
            desc = desc == null ? "" : desc.trim();
            String id = normalizeId(rawName);
            if (id.length() == 0) id = normalizeId(slug);
            if (id.length() == 0) id = "skill-" + (System.currentTimeMillis() / 1000L);
            if (id.length() > 64) id = trimDashes(id.substring(0, 64));
            if (desc.length() == 0) throw new IOException("SKILL.md 缺少 description，无法安装");
            if (desc.length() > 1024) desc = desc.substring(0, 1024);
            if (isBuiltin(ctx, id)) throw new IOException("与内置技能同名（" + id + "），不可覆盖");
            File skillsDir = new File(ctx.getFilesDir(), "skills");
            if (!skillsDir.exists() && !skillsDir.mkdirs()) throw new IOException("无法创建 skills 目录");
            target = new File(skillsDir, id);
            if (target.exists()) {
                backup = new File(work, "bak-" + System.nanoTime());
                if (!target.renameTo(backup)) { backup = null; throw new IOException("无法备份旧技能目录"); }
            }
            boolean moved = root.renameTo(target);
            if (!moved) copyRec(root, target);
            if (backup != null) { deleteRec(backup); backup = null; }
            if (!root.equals(stage)) deleteRec(stage);
            String shown = (apiName != null && apiName.length() > 0) ? apiName : id;
            return new Result(true, id, "已安装：" + shown + "（ID: " + id + "）");
        } catch (Exception e) {
            if (backup != null && backup.exists() && target != null) {
                if (target.exists()) deleteRec(target);
                backup.renameTo(target);
            }
            deleteRec(stage);
            return new Result(false, null, "安装失败：" + friendly(e));
        }
    }

    private static void downloadToFile(String urlStr, File outFile, long maxBytes) throws IOException {
        String cur = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = null;
            try {
                URL u = new URL(cur);
                c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept", "application/zip, application/octet-stream, */*");
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.length() == 0) throw new IOException("重定向缺少地址");
                    cur = new URL(u, loc).toString();
                    continue;
                }
                if (code >= 400) throw new IOException("下载失败 HTTP " + code);
                long declared = -1;
                String cl = c.getHeaderField("Content-Length");
                if (cl != null) { try { declared = Long.parseLong(cl.trim()); } catch (Exception ignored) {} }
                if (declared > maxBytes) throw new IOException("技能包过大（超过 32MB）");
                InputStream in = c.getInputStream();
                FileOutputStream fos = new FileOutputStream(outFile);
                try {
                    byte[] buf = new byte[8192];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > maxBytes) throw new IOException("技能包过大（超过 32MB）");
                        fos.write(buf, 0, n);
                    }
                    fos.flush();
                } finally {
                    try { fos.close(); } catch (Exception ignored) {}
                    try { in.close(); } catch (Exception ignored) {}
                }
                return;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw new IOException("重定向次数过多");
    }

    private static boolean isBuiltin(Context ctx, String id) {
        SQLiteDatabase db = null;
        Cursor c = null;
        try {
            File dbFile = ctx.getDatabasePath("eta.db");
            if (dbFile.exists()) {
                db = SQLiteDatabase.openDatabase(dbFile.getPath(), null, SQLiteDatabase.OPEN_READONLY);
                c = db.rawQuery("SELECT source FROM skill_registry WHERE skill_id = ?", new String[]{id});
                if (c.moveToFirst()) {
                    String src = c.isNull(0) ? "" : c.getString(0);
                    if ("builtin".equals(src)) return true;
                }
            }
        } catch (Exception ignored) {
        } finally {
            try { if (c != null) c.close(); } catch (Exception ignored) {}
            try { if (db != null) db.close(); } catch (Exception ignored) {}
        }
        try {
            InputStream in = ctx.getAssets().open("builtin_skills/manifest.json");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            org.json.JSONArray arr = new org.json.JSONObject(new String(bos.toByteArray(), "UTF-8")).optJSONArray("skills");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o != null && id.equals(o.optString("id"))) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static String normalizeId(String s) {
        if (s == null) return "";
        String lower = s.trim().toLowerCase(Locale.ROOT);
        StringBuilder b = new StringBuilder();
        boolean dash = false;
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            boolean ok = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9');
            if (ok) {
                b.append(ch);
                dash = false;
            } else if (!dash && b.length() > 0) {
                b.append('-');
                dash = true;
            }
        }
        return trimDashes(b.toString());
    }

    private static String trimDashes(String s) {
        int a = 0, z = s.length();
        while (a < z && s.charAt(a) == '-') a++;
        while (z > a && s.charAt(z - 1) == '-') z--;
        return s.substring(a, z);
    }

    private static String readUtf8(File file) throws IOException {
        if (!file.isFile()) throw new IOException("缺少 SKILL.md");
        long len = file.length();
        if (len > 524288L) throw new IOException("SKILL.md 超过 512KB 限制");
        byte[] data = new byte[(int) len];
        FileInputStream in = new FileInputStream(file);
        try {
            int off = 0, n;
            while (off < data.length && (n = in.read(data, off, data.length - off)) > 0) off += n;
            if (off != data.length) throw new IOException("读取 SKILL.md 失败");
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
        CharsetDecoder dec = Charset.forName("UTF-8").newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return dec.decode(java.nio.ByteBuffer.wrap(data)).toString();
        } catch (Exception e) {
            throw new IOException("SKILL.md 不是有效的 UTF-8 文本");
        }
    }

    private static Map<String, String> parseFrontmatter(String md) throws IOException {
        String text = md;
        if (text.length() > 0 && text.charAt(0) == '\uFEFF') text = text.substring(1);
        String[] lines = text.split("\n", -1);
        if (lines.length < 2) throw new IOException("SKILL.md 缺少 YAML frontmatter");
        if (!"---".equals(lines[0].replace("\r", "").trim())) throw new IOException("SKILL.md 必须以 --- frontmatter 开头");
        int end = -1;
        for (int i = 1; i < lines.length; i++) {
            if ("---".equals(lines[i].replace("\r", "").trim())) { end = i; break; }
        }
        if (end < 0) throw new IOException("SKILL.md frontmatter 未闭合");
        Map<String, String> map = new HashMap<String, String>();
        for (int i = 1; i < end; i++) {
            String raw = lines[i].replace("\r", "");
            if (raw.trim().length() == 0) continue;
            char c0 = raw.charAt(0);
            if (c0 == ' ' || c0 == '\t') continue;
            int colon = raw.indexOf(':');
            if (colon <= 0) continue;
            String key = raw.substring(0, colon).trim();
            String val = raw.substring(colon + 1).trim();
            if (val.equals("|") || val.equals(">") || val.equals("|-") || val.equals(">-")
                    || val.equals("|+") || val.equals(">+")) {
                boolean fold = val.charAt(0) == '>';
                StringBuilder sb = new StringBuilder();
                int j = i + 1;
                while (j < end) {
                    String l = lines[j].replace("\r", "");
                    if (l.length() == 0) { sb.append("\n"); j++; continue; }
                    char ch = l.charAt(0);
                    if (ch != ' ' && ch != '\t') break;
                    String stripped = l.replaceFirst("^[ \\t]+", "");
                    if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append(fold ? ' ' : '\n');
                    sb.append(stripped);
                    j++;
                }
                i = j - 1;
                map.put(key, sb.toString().trim());
            } else {
                if (val.length() >= 2 && ((val.charAt(0) == '"' && val.charAt(val.length() - 1) == '"')
                        || (val.charAt(0) == '\'' && val.charAt(val.length() - 1) == '\''))) {
                    val = val.substring(1, val.length() - 1);
                }
                map.put(key, val.trim());
            }
        }
        return map;
    }

    private static void extractZip(File zip, File dest) throws IOException {
        if (!zip.isFile() || zip.length() == 0) throw new IOException("ZIP 文件为空或不存在");
        if (zip.length() > MAX_SINGLE) throw new IOException("ZIP 超过 32MB 限制");
        String destCanon = dest.getCanonicalPath();
        ZipInputStream zis = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 8192));
        int entries = 0;
        long total = 0;
        try {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zis.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_ENTRIES) throw new IOException("ZIP 条目数超过 " + MAX_ENTRIES);
                String raw = e.getName();
                if (raw == null) continue;
                String name = raw.replace('\\', '/');
                while (name.endsWith("/")) name = name.substring(0, name.length() - 1);
                if (name.length() == 0 || name.startsWith("__MACOSX/") || name.equals(".DS_Store")) continue;
                String[] parts = name.split("/");
                if (parts.length > 16) throw new IOException("ZIP 路径层级过深");
                StringBuilder rel = new StringBuilder();
                for (int i = 0; i < parts.length; i++) {
                    String p = parts[i];
                    if (p.length() == 0 || p.equals(".") || p.equals("..")) throw new IOException("ZIP 包含不安全的路径");
                    if (p.indexOf('\0') >= 0 || p.length() > 255) throw new IOException("ZIP 包含非法文件名");
                    if (i == 0 && p.length() >= 2 && p.charAt(1) == ':') throw new IOException("ZIP 包含不安全的路径");
                    if (i > 0) rel.append(File.separatorChar);
                    rel.append(p);
                }
                File out = new File(dest, rel.toString());
                String outCanon = out.getCanonicalPath();
                if (!outCanon.startsWith(destCanon + File.separator)) throw new IOException("ZIP 条目越界");
                if (e.isDirectory()) {
                    if (!out.isDirectory() && !out.mkdirs()) throw new IOException("无法创建目录");
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("无法创建目录");
                long written = 0;
                FileOutputStream fos = new FileOutputStream(out);
                try {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        written += n;
                        total += n;
                        if (written > MAX_SINGLE) throw new IOException("压缩包内单个文件超过 32MB 限制");
                        if (total > MAX_TOTAL) throw new IOException("解压后总大小超过 128MB 限制");
                        fos.write(buf, 0, n);
                    }
                } finally {
                    try { fos.close(); } catch (Exception ignored) {}
                }
                try { zis.closeEntry(); } catch (Exception ignored) {}
            }
        } finally {
            try { zis.close(); } catch (Exception ignored) {}
        }
        if (entries == 0) throw new IOException("ZIP 为空或格式无效");
    }

    private static File findSkillRoot(File stage) throws IOException {
        if (new File(stage, "SKILL.md").isFile()) return stage;
        List<File> cands = new ArrayList<File>();
        collectRoots(stage, 0, cands);
        if (cands.size() == 1) return cands.get(0);
        if (cands.size() > 1) throw new IOException("压缩包内包含多个 Skill 目录（" + cands.size() + " 个）");
        throw new IOException("技能包内未找到 SKILL.md");
    }

    private static void collectRoots(File dir, int depth, List<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (int i = 0; i < fs.length; i++) {
            File f = fs[i];
            if (!f.isDirectory()) continue;
            if (f.getName().startsWith(".")) continue;
            if (new File(f, "SKILL.md").isFile()) { out.add(f); continue; }
            if (depth < 1) collectRoots(f, depth + 1, out);
        }
    }

    private static void copyRec(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            if (!dst.exists() && !dst.mkdirs()) throw new IOException("无法创建目录");
            File[] fs = src.listFiles();
            if (fs != null) for (int i = 0; i < fs.length; i++) copyRec(fs[i], new File(dst, fs[i].getName()));
        } else {
            File p = dst.getParentFile();
            if (p != null && !p.isDirectory() && !p.mkdirs()) throw new IOException("无法创建目录");
            FileInputStream in = new FileInputStream(src);
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                try { out.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (int i = 0; i < fs.length; i++) deleteRec(fs[i]);
        }
        f.delete();
    }

    private static String friendly(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        if (m == null || m.trim().length() == 0) m = e.getClass().getSimpleName();
        m = m.replace('\n', ' ').trim();
        return m.length() > 200 ? m.substring(0, 200) + "…" : m;
    }

    private Installer() {}
}
