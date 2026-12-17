package io.github.mangi.eta.skillhub;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.CharsetDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Built-in Tencent SkillHub store for KS Code.
 * Programmatic UI (no app resources required) + stdlib HTTP/zip.
 */
public class SkillHubStoreActivity extends Activity {
    private static final String API = "https://api.skillhub.cn";
    private static final String UA = "EtaSkillHubStore/1.0 (Android)";
    private static final int REQ_ZIP = 1001;
    private static final int MAX_ENTRIES = 2048;
    private static final long MAX_SINGLE = 33554432L;
    private static final long MAX_TOTAL = 134217728L;
    private static final int PAGE_SIZE = 20;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private int bg, cardBg, textColor, subColor, lineColor, accent = 0xFF006EFF, okColor = 0xFF00A870;
    private boolean night;

    private EditText searchEdit;
    private LinearLayout categoryBar;
    private LinearLayout resultsBox;
    private TextView statusView;
    private Button loadMoreBtn;
    private ScrollView resultsScroll;

    private final List<String[]> categories = new ArrayList<String[]>(); // [key, name]
    private String currentCategory = "";
    private String currentKeyword = "";
    private int currentPage = 1;
    private int totalCount = 0;
    private boolean loading = false;
    private ProgressDialog pendingPd;
    private final List<Skill> skills = new ArrayList<Skill>();

    static class Skill {
        String slug = "", name = "", desc = "", owner = "", version = "", category = "", source = "", homepage = "";
        long downloads = 0, stars = 0;
        boolean verified = false;
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable rounded(int fill, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), strokeColor);
        return d;
    }

    private boolean isNight() {
        int mode = getResources().getConfiguration().uiMode & 0x30; // UI_MODE_NIGHT_MASK
        return mode == 0x20; // UI_MODE_NIGHT_YES
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        night = isNight();
        bg = night ? 0xFF121316 : 0xFFF4F6F9;
        cardBg = night ? 0xFF1E2126 : 0xFFFFFFFF;
        textColor = night ? 0xFFF0F1F3 : 0xFF15171A;
        subColor = night ? 0xFF9AA1AC : 0xFF6A7280;
        lineColor = night ? 0xFF2C313A : 0xFFE3E7EE;
        if (getWindow() != null) {
            getWindow().setStatusBarColor(accent);
            getWindow().getDecorView().setSystemUiVisibility(0);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        int statusBar = 0;
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) statusBar = getResources().getDimensionPixelSize(id);
        root.setPadding(0, 0, 0, 0);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackgroundColor(accent);
        header.setPadding(dp(14), dp(10), dp(14), dp(12));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("腾讯 SkillHub · 技能商店");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        Button zipBtn = new Button(this);
        zipBtn.setText("本地 ZIP");
        zipBtn.setAllCaps(false);
        zipBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        zipBtn.setTextColor(Color.WHITE);
        zipBtn.setBackground(rounded(0x33FFFFFF, 14, 0, 0));
        zipBtn.setPadding(dp(10), dp(3), dp(10), dp(3));
        zipBtn.setMinWidth(0);
        zipBtn.setMinimumWidth(0);
        zipBtn.setMinimumHeight(0);
        zipBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { pickLocalZip(); }
        });
        titleRow.addView(zipBtn, new LinearLayout.LayoutParams(-2, dp(30)));
        header.addView(titleRow);

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(-1, -2);
        srLp.topMargin = dp(8);
        searchEdit = new EditText(this);
        searchEdit.setSingleLine(true);
        searchEdit.setHint("搜索在线 Skill：周报、PPT、PDF、爬虫…");
        searchEdit.setHintTextColor(0xFFB9C6E6);
        searchEdit.setTextColor(Color.WHITE);
        searchEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        searchEdit.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchEdit.setInputType(InputType.TYPE_CLASS_TEXT);
        searchEdit.setBackground(rounded(0x26FFFFFF, 10, 0, 0));
        searchEdit.setPadding(dp(12), dp(7), dp(12), dp(7));
        searchEdit.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v, int actionId, android.view.KeyEvent event) {
                doSearch();
                return true;
            }
        });
        searchRow.addView(searchEdit, new LinearLayout.LayoutParams(0, dp(40), 1f));
        Button searchBtn = new Button(this);
        searchBtn.setText("搜索");
        searchBtn.setAllCaps(false);
        searchBtn.setTextColor(accent);
        searchBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        searchBtn.setTypeface(Typeface.DEFAULT_BOLD);
        searchBtn.setBackground(rounded(Color.WHITE, 10, 0, 0));
        searchBtn.setPadding(dp(14), 0, dp(14), 0);
        searchBtn.setMinWidth(0);
        searchBtn.setMinimumWidth(0);
        searchBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { doSearch(); }
        });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-2, dp(40));
        sbLp.leftMargin = dp(8);
        searchRow.addView(searchBtn, sbLp);
        header.addView(searchRow, srLp);

        // Category chips
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setBackgroundColor(bg);
        hsv.setPadding(0, dp(4), 0, dp(2));
        categoryBar = new LinearLayout(this);
        categoryBar.setOrientation(LinearLayout.HORIZONTAL);
        categoryBar.setPadding(dp(10), dp(2), dp(10), dp(2));
        hsv.addView(categoryBar, new ViewGroup.LayoutParams(-2, -2));
        root.addView(hsv, new LinearLayout.LayoutParams(-1, -2));

        // Status
        statusView = new TextView(this);
        statusView.setTextColor(subColor);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setPadding(dp(16), dp(6), dp(16), dp(2));
        statusView.setText("正在加载 SkillHub…");
        root.addView(statusView, new LinearLayout.LayoutParams(-1, -2));

        // Results
        resultsScroll = new ScrollView(this);
        resultsScroll.setFillViewport(true);
        resultsBox = new LinearLayout(this);
        resultsBox.setOrientation(LinearLayout.VERTICAL);
        resultsBox.setPadding(dp(12), dp(4), dp(12), dp(16));
        resultsScroll.addView(resultsBox, new ViewGroup.LayoutParams(-1, -2));
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        root.addView(resultsScroll, rsLp);

        setContentView(root);

        // Seed categories (API refresh below)
        String[][] defaults = new String[][]{
                {"", "全部"}, {"office-efficiency", "办公效率"}, {"content-creation", "内容创作"},
                {"dev-programming", "开发编程"}, {"data-analysis", "数据分析"}, {"design-media", "设计多媒体"},
                {"ai-agent", "AI Agent"}, {"knowledge-management", "知识管理"}, {"business-ops", "商业运营"},
                {"education", "教育学习"}, {"professional", "行业专业"}, {"it-ops-security", "IT 运维与安全"},
                {"life-service", "生活服务"}
        };
        for (int i = 0; i < defaults.length; i++) {
            categories.add(new String[]{defaults[i][0], defaults[i][1]});
        }
        renderCategories();
        loadCategories();
        loadPage(true);
    }

    private void doSearch() {
        if (searchEdit == null) return;
        Editable e = searchEdit.getText();
        currentKeyword = e == null ? "" : e.toString().trim();
        currentPage = 1;
        loadPage(true);
    }

    private void renderCategories() {
        if (categoryBar == null) return;
        categoryBar.removeAllViews();
        for (int i = 0; i < categories.size(); i++) {
            final String key = categories.get(i)[0];
            String name = categories.get(i)[1];
            Button b = new Button(this);
            b.setText(name);
            b.setAllCaps(false);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            boolean sel = key.equals(currentCategory);
            b.setTextColor(sel ? Color.WHITE : textColor);
            b.setBackground(rounded(sel ? accent : cardBg, 16, sel ? 0 : lineColor, sel ? 0 : 1));
            b.setPadding(dp(14), 0, dp(14), 0);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinimumHeight(0);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    currentCategory = key;
                    currentPage = 1;
                    renderCategories();
                    loadPage(true);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(34));
            lp.rightMargin = dp(8);
            categoryBar.addView(b, lp);
        }
    }

    private void loadCategories() {
        io.execute(new Runnable() {
            public void run() {
                try {
                    String res = httpGet(API + "/api/v1/categories");
                    JSONObject obj = new JSONObject(res);
                    JSONArray items = obj.optJSONArray("items");
                    if (items == null || items.length() == 0) return;
                    final List<String[]> list = new ArrayList<String[]>();
                    list.add(new String[]{"", "全部"});
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        String k = it.optString("key", "");
                        String n = it.optString("name", k);
                        if (k.length() > 0 && !"pay-skill".equals(k)) list.add(new String[]{k, n.length() > 0 ? n : k});
                    }
                    if (list.size() <= 1) return;
                    main.post(new Runnable() {
                        public void run() {
                            if (isFinishing()) return;
                            categories.clear();
                            categories.addAll(list);
                            renderCategories();
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        });
    }

    private String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private String httpGet(String urlStr) throws IOException {
        String cur = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = null;
            try {
                URL u = new URL(cur);
                c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(15000);
                c.setReadTimeout(25000);
                c.setRequestProperty("User-Agent", UA);
                c.setRequestProperty("Accept", "application/json, */*");
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.length() == 0) throw new IOException("重定向缺少地址");
                    cur = new URL(u, loc).toString();
                    continue;
                }
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                String body = "";
                if (in != null) {
                    byte[] data = readLimited(in, 4 * 1024 * 1024, "响应过大");
                    body = new String(data, "UTF-8");
                }
                if (code >= 400) throw new IOException("HTTP " + code + (body.length() > 0 ? " " + trim(body, 160) : ""));
                return body;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw new IOException("重定向次数过多");
    }

    private void downloadToFile(String urlStr, File outFile, long maxBytes) throws IOException {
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
                if (code >= 400) {
                    String err = "";
                    InputStream es = c.getErrorStream();
                    if (es != null) {
                        try { err = new String(readLimited(es, 4096, "err"), "UTF-8"); } catch (Exception ignored) {}
                    }
                    throw new IOException("下载失败 HTTP " + code + (err.length() > 0 ? " " + trim(err, 120) : ""));
                }
                long declared = -1;
                String cl = c.getHeaderField("Content-Length");
                if (cl != null) { try { declared = Long.parseLong(cl.trim()); } catch (Exception ignored) {} }
                if (declared > maxBytes) throw new IOException("技能包过大（超过 " + (maxBytes / 1024 / 1024) + "MB）");
                InputStream in = c.getInputStream();
                FileOutputStream fos = new FileOutputStream(outFile);
                try {
                    byte[] buf = new byte[8192];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > maxBytes) throw new IOException("技能包过大（超过 " + (maxBytes / 1024 / 1024) + "MB）");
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

    private static byte[] readLimited(InputStream in, int limit, String errMsg) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) throw new IOException(errMsg);
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }

    private static String trim(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private void loadPage(final boolean reset) {
        if (loading) return;
        loading = true;
        if (reset) {
            currentPage = 1;
            skills.clear();
            resultsBox.removeAllViews();
            statusView.setText("正在加载 SkillHub…");
            statusView.setOnClickListener(null);
        }
        final int page = currentPage;
        final String kw = currentKeyword;
        final String cat = currentCategory;
        io.execute(new Runnable() {
            public void run() {
                String url = API + "/api/skills?page=" + page + "&pageSize=" + PAGE_SIZE
                        + "&order=desc&sortBy=" + (kw.length() > 0 ? "score" : "downloads");
                if (kw.length() > 0) url += "&keyword=" + enc(kw);
                if (cat.length() > 0) url += "&category=" + enc(cat);
                try {
                    String res = httpGet(url);
                    JSONObject root = new JSONObject(res);
                    int code = root.optInt("code", -1);
                    if (code != 0) throw new IOException("接口返回 code=" + code);
                    JSONObject data = root.optJSONObject("data");
                    if (data == null) throw new IOException("响应缺少 data");
                    final int total = data.optInt("total", 0);
                    JSONArray arr = data.optJSONArray("skills");
                    final List<Skill> got = new ArrayList<Skill>();
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o == null) continue;
                            Skill s = new Skill();
                            s.slug = jstr(o, "slug");
                            s.name = first(jstr(o, "name"), s.slug);
                            s.desc = first(jstr(o, "description_zh"), jstr(o, "description"));
                            s.owner = jstr(o, "ownerName");
                            s.version = jstr(o, "version");
                            s.category = jstr(o, "category");
                            s.source = jstr(o, "source");
                            s.homepage = jstr(o, "homepage");
                            s.downloads = o.optLong("downloads", 0);
                            s.stars = o.optLong("stars", 0);
                            s.verified = o.optBoolean("verified", false);
                            got.add(s);
                        }
                    }
                    main.post(new Runnable() {
                        public void run() {
                            if (isFinishing()) return;
                            loading = false;
                            totalCount = total;
                            if (reset) skills.clear();
                            skills.addAll(got);
                            renderRows();
                            if (skills.isEmpty()) {
                                statusView.setText("没有找到匹配的 Skill，换个关键词或分类试试");
                            } else {
                                statusView.setText("共找到 " + total + " 个 Skill，已加载 " + skills.size() + " 个");
                            }
                        }
                    });
                } catch (final Exception e) {
                    main.post(new Runnable() {
                        public void run() {
                            if (isFinishing()) return;
                            loading = false;
                            statusView.setText("加载失败：" + friendly(e) + "（点这里重试）");
                            statusView.setOnClickListener(new View.OnClickListener() {
                                public void onClick(View v) { loadPage(true); }
                            });
                            if (!reset) Toast.makeText(SkillHubStoreActivity.this, "加载失败：" + friendly(e), Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        });
    }

    private static String jstr(JSONObject o, String key) {
        if (o == null || o.isNull(key)) return "";
        String v = o.optString(key, "");
        return v == null ? "" : v;
    }

    private static String first(String a, String b) {
        return a != null && a.trim().length() > 0 ? a : (b == null ? "" : b);
    }

    private boolean isInstalled(String slug) {
        if (slug == null || slug.length() == 0) return false;
        SharedPreferences sp = getSharedPreferences("skillhub_store", MODE_PRIVATE);
        String id = sp.getString("installed_" + slug, null);
        return id != null && id.length() > 0;
    }

    private void renderRows() {
        resultsBox.removeAllViews();
        for (int i = 0; i < skills.size(); i++) {
            resultsBox.addView(buildCard(skills.get(i)));
        }
        if (skills.size() < totalCount) {
            Button more = new Button(this);
            more.setText("加载更多（还有 " + Math.max(0, totalCount - skills.size()) + " 个）");
            more.setAllCaps(false);
            more.setTextColor(accent);
            more.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            more.setBackground(rounded(cardBg, 12, lineColor, 1));
            more.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (loading) return;
                    currentPage++;
                    statusView.setText("加载中…");
                    loadPage(false);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(44));
            lp.topMargin = dp(4);
            resultsBox.addView(more, lp);
        }
    }

    private View buildCard(final Skill s) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(cardBg, 14, lineColor, 1));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.bottomMargin = dp(10);
        card.setLayoutParams(clp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(this);
        name.setText(s.name);
        name.setTextColor(textColor);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setMaxLines(2);
        top.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
        if (isInstalled(s.slug)) {
            TextView badge = new TextView(this);
            badge.setText("已安装");
            badge.setTextColor(okColor);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            badge.setPadding(dp(8), dp(2), dp(8), dp(2));
            badge.setBackground(rounded(night ? 0xFF123326 : 0xFFE6F7F0, 10, 0, 0));
            top.addView(badge);
        }
        card.addView(top);

        TextView meta = new TextView(this);
        StringBuilder sb = new StringBuilder();
        if (s.owner.length() > 0) sb.append("@").append(s.owner).append(" · ");
        if (s.version.length() > 0) sb.append("v").append(s.version).append(" · ");
        sb.append(fmtCount(s.downloads)).append(" 次下载");
        if (s.stars > 0) sb.append(" · ").append(fmtCount(s.stars)).append(" 收藏");
        if (s.source.length() > 0) sb.append(" · ").append(sourceLabel(s.source));
        meta.setText(sb.toString());
        meta.setTextColor(subColor);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
        mlp.topMargin = dp(4);
        card.addView(meta, mlp);

        TextView desc = new TextView(this);
        desc.setText(s.desc.length() > 0 ? s.desc : "（暂无描述）");
        desc.setTextColor(subColor);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        desc.setMaxLines(2);
        desc.setEllipsize(android.text.TextUtils.TruncateAt.END);
        desc.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, -2);
        dlp.topMargin = dp(6);
        card.addView(desc, dlp);

        card.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openDetail(s); }
        });
        return card;
    }

    private static String sourceLabel(String src) {
        if ("official".equals(src)) return "官方";
        if ("enterprise".equals(src)) return "企业";
        if ("clawhub".equals(src)) return "ClawHub";
        if ("community".equals(src)) return "社区";
        return src;
    }

    private static String fmtCount(long n) {
        if (n >= 100000000L) return String.format(Locale.US, "%.1f亿", n / 100000000.0);
        if (n >= 10000L) return String.format(Locale.US, "%.1f万", n / 10000.0);
        return String.valueOf(n);
    }

    private void openDetail(final Skill s) {
        final ProgressDialog pd = new ProgressDialog(this);
        pd.setMessage("正在加载 Skill 详情…");
        pd.setCancelable(true);
        pd.show();
        io.execute(new Runnable() {
            public void run() {
                String detail = null;
                try {
                    String res = httpGet(API + "/api/v1/skills/" + enc(s.slug));
                    JSONObject o = new JSONObject(res);
                    JSONObject sk = o.optJSONObject("skill");
                    JSONObject lv = o.optJSONObject("latestVersion");
                    JSONObject ow = o.optJSONObject("owner");
                    JSONObject st = sk == null ? null : sk.optJSONObject("stats");
                    StringBuilder b = new StringBuilder();
                    String summary = sk == null ? "" : first(jstr(sk, "summary_zh"), first(jstr(sk, "summary"), s.desc));
                    b.append(summary).append("\n\n");
                    String owner = ow == null ? s.owner : first(jstr(ow, "displayName"), jstr(ow, "handle"));
                    if (owner.length() > 0) b.append("作者：").append(owner).append("\n");
                    String ver = lv == null ? s.version : jstr(lv, "version");
                    if (ver.length() > 0) b.append("版本：").append(ver).append("\n");
                    long dl = st == null ? s.downloads : st.optLong("downloads", s.downloads);
                    long sr = st == null ? s.stars : st.optLong("stars", s.stars);
                    b.append("下载：").append(fmtCount(dl)).append(" · 收藏：").append(fmtCount(sr)).append("\n");
                    if (sk != null && jstr(sk, "category").length() > 0) b.append("分类：").append(jstr(sk, "category")).append("\n");
                    JSONObject sr2 = o.optJSONObject("securityReports");
                    if (sr2 != null) {
                        JSONObject keen = sr2.optJSONObject("keen");
                        JSONObject sanbu = sr2.optJSONObject("sanbu");
                        String k = keen == null ? "" : jstr(keen, "statusText");
                        String sb2 = sanbu == null ? "" : jstr(sanbu, "statusText");
                        if (k.length() > 0 || sb2.length() > 0) {
                            b.append("安全审核：");
                            if (k.length() > 0) b.append("科恩 ").append(k);
                            if (sb2.length() > 0) b.append(k.length() > 0 ? "；" : "").append("三布 ").append(sb2);
                            b.append("\n");
                        }
                    }
                    if (sk != null && sk.optJSONObject("labels") != null) {
                        JSONObject lb = sk.optJSONObject("labels");
                        if ("true".equals(jstr(lb, "requires_api_key"))) b.append("提示：该技能可能需要 API Key\n");
                        if ("paid".equals(jstr(lb, "pricing_type"))) b.append("提示：该技能为付费 Skill\n");
                    }
                    if (s.homepage.length() > 0) b.append("\n").append(s.homepage);
                    detail = b.toString().trim();
                } catch (Exception e) {
                    detail = s.desc + "\n\n作者：" + s.owner + "\n版本：" + s.version
                            + "\n下载：" + fmtCount(s.downloads) + "\n\n（详情接口暂时不可用：" + friendly(e) + "）";
                }
                final String msg = detail;
                main.post(new Runnable() {
                    public void run() {
                        try { if (pd.isShowing()) pd.dismiss(); } catch (Exception ignored) {}
                        if (isFinishing()) return;
                        AlertDialog.Builder b = new AlertDialog.Builder(SkillHubStoreActivity.this);
                        b.setTitle(s.name);
                        b.setMessage(msg);
                        b.setPositiveButton("安装", new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) { installOnline(s); }
                        });
                        b.setNegativeButton("关闭", null);
                        b.show();
                    }
                });
            }
        });
    }

    public interface InstallCallback {
        void onResult(boolean ok, String id, String message);
    }

    private void installOnline(final Skill s) {
        if (isInstalled(s.slug)) {
            AlertDialog.Builder b = new AlertDialog.Builder(this);
            b.setTitle("重新安装？");
            b.setMessage("“" + s.name + "” 已经安装过，继续会覆盖安装。");
            b.setPositiveButton("继续安装", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface d, int w) { requestInstall(s); }
            });
            b.setNegativeButton("取消", null);
            b.show();
        } else {
            requestInstall(s);
        }
    }

    private void requestInstall(final Skill s) {
        beginPending("正在通过 SkillHub 安装：" + s.name);
        io.execute(new Runnable() {
            public void run() {
                Installer.Result r;
                try {
                    r = Installer.downloadAndInstall(getApplicationContext(), s.slug, s.version, s.name, s.desc);
                } catch (Throwable e) {
                    r = new Installer.Result(false, null, "安装失败：" + friendly(e));
                }
                final Installer.Result result = r;
                main.post(new Runnable() {
                    public void run() { handleInstallResult(s.slug, result); }
                });
            }
        });
    }

    private void beginPending(String message) {
        dismissPending();
        pendingPd = new ProgressDialog(this);
        pendingPd.setMessage(message);
        pendingPd.setCancelable(false);
        pendingPd.show();
    }

    private void dismissPending() {
        try { if (pendingPd != null && pendingPd.isShowing()) pendingPd.dismiss(); } catch (Exception ignored) {}
        pendingPd = null;
    }

    private void handleInstallResult(String slug, Installer.Result r) {
        dismissPending();
        boolean ok = r != null && r.ok;
        String id = r == null ? null : r.id;
        String message = r == null ? "安装失败" : r.message;
        if (ok && slug != null && slug.length() > 0 && id != null && id.length() > 0) {
            getSharedPreferences("skillhub_store", MODE_PRIVATE).edit()
                    .putString("installed_" + slug, id).commit();
        }
        if (ok) {
            setResult(RESULT_OK);
        }
        if (!isFinishing()) {
            Toast.makeText(this, message == null ? (ok ? "安装成功" : "安装失败") : message, Toast.LENGTH_LONG).show();
            renderRows();
        }
    }

    private void pickLocalZip() {
        Intent i = new Intent("android.intent.action.OPEN_DOCUMENT");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra("android.intent.extra.MIME_TYPES",
                new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        try {
            startActivityForResult(i, REQ_ZIP);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开文件选择器：" + friendly(e), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_ZIP || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        beginPending("正在准备本地 ZIP 安装…");
        io.execute(new Runnable() {
            public void run() {
                Installer.Result r;
                try {
                    r = Installer.installFromUri(getApplicationContext(), uri, null, null);
                } catch (Throwable e) {
                    r = new Installer.Result(false, null, "安装失败：" + friendly(e));
                }
                final Installer.Result result = r;
                main.post(new Runnable() {
                    public void run() { handleInstallResult(null, result); }
                });
            }
        });
    }

    private static String friendly(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        if (m == null || m.trim().length() == 0) m = e.getClass().getSimpleName();
        m = m.replace('\n', ' ').trim();
        return m.length() > 200 ? m.substring(0, 200) + "…" : m;
    }

    @Override
    protected void onDestroy() {
        dismissPending();
        io.shutdownNow();
        super.onDestroy();
    }
}
