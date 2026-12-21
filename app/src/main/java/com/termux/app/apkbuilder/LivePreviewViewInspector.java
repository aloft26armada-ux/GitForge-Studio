package com.termux.app.apkbuilder;

import android.content.res.Resources;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Interactive Live Preview DevTools Engine for GitForge Studio.
 *
 * Provides:
 *  1. Live Android View hierarchy inspection (class, @+id, bounds, padding, visibility,
 *     click listener state, text preview) for the Zero-Install inline sandbox.
 *  2. Deepest visible widget hit-testing for tap-to-inspect overlay highlighting.
 *  3. Fast Logcat severity (ALL/ERROR/WARN/INFO/DEBUG) & keyword/tag filtering with counts.
 */
public final class LivePreviewViewInspector {

    private static final int MAX_DEPTH = 14;
    private static final int MAX_NODES = 240;

    // Matches standard Android logcat threadtime/brief lines: "12-21 10:12:33.123  1234  1234 E Tag: msg" or "E/Tag( 123): msg"
    private static final Pattern PAT_LOGCAT_LEVEL = Pattern.compile(
        "(?:^|\\s)([VDIWEFA])(?:/|\\s+[^\\s:]+\\s*:)");

    public static final class HitResult {
        @NonNull public final View view;
        @NonNull public final Rect boundsInRoot;
        @NonNull public final JSONObject metadata;

        public HitResult(@NonNull View view, @NonNull Rect boundsInRoot, @NonNull JSONObject metadata) {
            this.view = view;
            this.boundsInRoot = boundsInRoot;
            this.metadata = metadata;
        }
    }

    private LivePreviewViewInspector() {
    }

    @NonNull
    public static JSONObject inspectViewHierarchy(@Nullable View root, @Nullable Resources guestRes) {
        JSONObject out = new JSONObject();
        try {
            if (root == null) {
                return out.put("ok", true).put("node_count", 0).put("nodes", new JSONArray());
            }
            int[] counter = new int[]{0};
            JSONArray flat = new JSONArray();
            if (root instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) root;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    View child = vg.getChildAt(i);
                    if (child != null) {
                        collectHierarchy(child, root, guestRes, 0, counter, flat);
                    }
                }
            } else {
                collectHierarchy(root, root, guestRes, 0, counter, flat);
            }
            out.put("ok", true)
                .put("root_width", root.getWidth())
                .put("root_height", root.getHeight())
                .put("node_count", counter[0])
                .put("nodes", flat);
        } catch (Throwable t) {
            try {
                out.put("ok", false).put("error", t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static void collectHierarchy(@NonNull View view, @NonNull View root,
                                         @Nullable Resources guestRes, int depth,
                                         @NonNull int[] counter, @NonNull JSONArray flatOut) {
        if (depth > MAX_DEPTH || counter[0] >= MAX_NODES) return;
        counter[0]++;
        Rect bounds = computeBoundsRelativeToRoot(view, root);
        JSONObject meta = describeView(view, bounds, guestRes, depth);
        flatOut.put(meta);
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child != null) {
                    collectHierarchy(child, root, guestRes, depth + 1, counter, flatOut);
                }
            }
        }
    }

    @Nullable
    public static HitResult hitTestDeepestView(@Nullable View root, float xInRoot, float yInRoot,
                                               @Nullable Resources guestRes) {
        if (root == null) return null;
        View target = findDeepestVisibleChild(root, root, xInRoot, yInRoot, 0);
        if (target == null) return null;
        Rect bounds = computeBoundsRelativeToRoot(target, root);
        JSONObject meta = describeView(target, bounds, guestRes, 0);
        return new HitResult(target, bounds, meta);
    }

    @Nullable
    private static View findDeepestVisibleChild(@NonNull View current, @NonNull View root,
                                                float xInRoot, float yInRoot, int depth) {
        if (depth > MAX_DEPTH || current.getVisibility() != View.VISIBLE) return null;
        Rect r = computeBoundsRelativeToRoot(current, root);
        if (r.width() <= 0 || r.height() <= 0) return null;
        if (current != root && !r.contains(Math.round(xInRoot), Math.round(yInRoot))) {
            return null;
        }
        if (current instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) current;
            // Traverse top-most children first (reverse draw order)
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                View child = vg.getChildAt(i);
                if (child == null) continue;
                View hit = findDeepestVisibleChild(child, root, xInRoot, yInRoot, depth + 1);
                if (hit != null) return hit;
            }
        }
        return current == root ? null : current;
    }

    @NonNull
    public static Rect computeBoundsRelativeToRoot(@NonNull View view, @NonNull View root) {
        int left = 0;
        int top = 0;
        View cur = view;
        int guard = 0;
        while (cur != null && cur != root && guard++ < 48) {
            left += cur.getLeft() - cur.getScrollX() + Math.round(cur.getTranslationX());
            top += cur.getTop() - cur.getScrollY() + Math.round(cur.getTranslationY());
            if (cur.getParent() instanceof View) {
                cur = (View) cur.getParent();
            } else {
                break;
            }
        }
        return new Rect(left, top, left + view.getWidth(), top + view.getHeight());
    }

    @NonNull
    public static JSONObject describeView(@NonNull View view, @NonNull Rect bounds,
                                          @Nullable Resources guestRes, int depth) {
        JSONObject o = new JSONObject();
        try {
            String fullCls = view.getClass().getName();
            String simple = view.getClass().getSimpleName();
            if (simple.isEmpty()) {
                int dot = fullCls.lastIndexOf('.');
                simple = dot >= 0 ? fullCls.substring(dot + 1) : fullCls;
            }
            String idName = resolveViewIdName(view, guestRes);
            int vis = view.getVisibility();
            String visStr = vis == View.VISIBLE ? "VISIBLE" : (vis == View.INVISIBLE ? "INVISIBLE" : "GONE");
            String textPreview = "";
            if (view instanceof TextView) {
                CharSequence cs = ((TextView) view).getText();
                if (cs != null) {
                    String raw = cs.toString().replace('\n', ' ').trim();
                    textPreview = raw.length() > 120 ? (raw.substring(0, 120) + "…") : raw;
                }
            }
            o.put("depth", depth);
            o.put("class_name", fullCls);
            o.put("simple_name", simple);
            o.put("id", idName);
            o.put("visibility", visStr);
            o.put("left", bounds.left);
            o.put("top", bounds.top);
            o.put("width", bounds.width());
            o.put("height", bounds.height());
            o.put("padding", view.getPaddingLeft() + "," + view.getPaddingTop() + ","
                + view.getPaddingRight() + "," + view.getPaddingBottom());
            o.put("clickable", view.isClickable());
            o.put("has_click_listener", view.hasOnClickListeners());
            o.put("enabled", view.isEnabled());
            o.put("text", textPreview);
            o.put("child_count", view instanceof ViewGroup ? ((ViewGroup) view).getChildCount() : 0);
        } catch (Exception ignored) {
        }
        return o;
    }

    @NonNull
    private static String resolveViewIdName(@NonNull View view, @Nullable Resources guestRes) {
        int id = view.getId();
        if (id == View.NO_ID || id == 0) return "";
        if (guestRes != null) {
            try {
                String entry = guestRes.getResourceEntryName(id);
                if (entry != null && !entry.isEmpty()) return "@+id/" + entry;
            } catch (Throwable ignored) {
            }
        }
        try {
            Resources r = view.getResources();
            if (r != null) {
                String entry = r.getResourceEntryName(id);
                if (entry != null && !entry.isEmpty()) return "@+id/" + entry;
            }
        } catch (Throwable ignored) {
        }
        return String.format(Locale.US, "0x%08x", id);
    }

    /**
     * Classifies a logcat / runtime log line into ERROR, WARN, INFO, DEBUG, or OTHER.
     */
    @NonNull
    public static String classifyLogLineSeverity(@NonNull String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) return "OTHER";
        Matcher m = PAT_LOGCAT_LEVEL.matcher(trimmed);
        if (m.find()) {
            String lvl = m.group(1);
            if ("E".equals(lvl) || "F".equals(lvl) || "A".equals(lvl)) return "ERROR";
            if ("W".equals(lvl)) return "WARN";
            if ("I".equals(lvl)) return "INFO";
            if ("D".equals(lvl) || "V".equals(lvl)) return "DEBUG";
        }
        String low = trimmed.toLowerCase(Locale.US);
        if (low.contains("exception") || low.contains("fatal") || low.contains("crash")
                || low.contains("[err]") || low.contains("[error]") || low.startsWith("caused by:")) {
            return "ERROR";
        }
        if (low.contains("warn") || low.contains("[warn]")) {
            return "WARN";
        }
        if (low.contains("[info]") || low.startsWith("===") || low.startsWith("[")) {
            return "INFO";
        }
        return "OTHER";
    }

    /**
     * Filters raw Logcat / sandbox output by severity level (`ALL`, `ERROR`, `WARN`, `INFO`, `DEBUG`)
     * and optional case-insensitive search query (tag or message substring), returning matched lines
     * and per-severity counts.
     */
    @NonNull
    public static JSONObject filterLogcatLines(@Nullable String rawLogs,
                                               @Nullable String severityFilter,
                                               @Nullable String query) {
        JSONObject out = new JSONObject();
        try {
            String src = rawLogs != null ? rawLogs : "";
            String sev = severityFilter != null ? severityFilter.trim().toUpperCase(Locale.US) : "ALL";
            if (sev.isEmpty()) sev = "ALL";
            String q = query != null ? query.trim().toLowerCase(Locale.US) : "";

            int total = 0;
            int errors = 0;
            int warnings = 0;
            int infos = 0;
            int matched = 0;
            StringBuilder sb = new StringBuilder();

            for (String line : src.split("\\r?\\n")) {
                if (line.trim().isEmpty()) continue;
                total++;
                String cls = classifyLogLineSeverity(line);
                if ("ERROR".equals(cls)) errors++;
                else if ("WARN".equals(cls)) warnings++;
                else if ("INFO".equals(cls)) infos++;

                boolean sevOk = "ALL".equals(sev)
                    || ("ERROR".equals(sev) && "ERROR".equals(cls))
                    || ("WARN".equals(sev) && ("WARN".equals(cls) || "ERROR".equals(cls)))
                    || ("INFO".equals(sev) && "INFO".equals(cls))
                    || ("DEBUG".equals(sev) && "DEBUG".equals(cls));

                boolean qOk = q.isEmpty() || line.toLowerCase(Locale.US).contains(q);
                if (sevOk && qOk) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                    matched++;
                }
            }

            out.put("ok", true)
                .put("severity", sev)
                .put("query", query != null ? query : "")
                .put("total_lines", total)
                .put("matched_lines", matched)
                .put("error_count", errors)
                .put("warn_count", warnings)
                .put("info_count", infos)
                .put("filtered_logs", sb.toString());
        } catch (Exception e) {
            try { out.put("ok", false).put("error", String.valueOf(e.getMessage())); } catch (Exception ignored) {}
        }
        return out;
    }
}
