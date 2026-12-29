package com.max.dualframe;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 브이로그 편집 프로젝트(타임라인). 화면 회전·앱 재시작에도 남도록 JSON 파일로 자동 저장한다.
 * 시간 단위는 마이크로초(us), 위치는 결과 화면 기준 0..1 (y는 위에서부터).
 */
final class Project {
    static final String[] TRANSITIONS = {"없음", "디졸브", "페이드", "화이트", "슬라이드", "줌"};
    static final int TR_NONE = 0, TR_DISSOLVE = 1, TR_FADE = 2, TR_WHITE = 3, TR_SLIDE = 4, TR_ZOOM = 5;
    static final long TRANSITION_US = 600_000;
    static final long DEFAULT_PHOTO_US = 3_000_000;
    static final float[] TEXT_SIZES = {0.045f, 0.06f, 0.08f, 0.11f, 0.16f};
    static final String[] TEXT_SIZE_NAMES = {"작게", "보통", "크게", "아주 크게", "초대형"};

    static final class TextItem {
        String text = "";
        long startUs = 0;
        long endUs = -1;          // -1: 클립 끝까지
        int font = 0;
        int size = 1;
        int color = 0;
        int style = TextOverlay.STYLE_SHADOW;
        float x = 0.5f, y = 0.85f;
        boolean typing = true;
        boolean ai;               // AI 자동편집이 넣은 자막(다시 돌리면 교체)
        int kind;                 // 0 자막, 1 설명 글(포스트잇·말풍선 등)
        float scale = 1f;         // 크기 세밀 조정(배율)

        /** 결과 화면 짧은 변 대비 글자 크기. */
        float sizeFrac() {
            return TEXT_SIZES[Math.max(0, Math.min(TEXT_SIZES.length - 1, size))] * Math.max(0.3f, Math.min(3f, scale));
        }

        TextItem copy() {
            TextItem t = new TextItem();
            t.text = text; t.startUs = startUs; t.endUs = endUs; t.font = font; t.size = size;
            t.color = color; t.style = style; t.x = x; t.y = y; t.typing = typing; t.ai = ai;
            t.kind = kind; t.scale = scale;
            return t;
        }
    }

    static final class Sticker {
        Uri uri;
        float x = 0.75f, y = 0.3f;
        float scale = 0.3f;       // 결과 화면 짧은 변 대비 너비
        long startUs = 0;
        long endUs = -1;
    }

    static final class Clip {
        static final int VIDEO = 0, PHOTO = 1;
        int type = VIDEO;
        Uri uri;
        long sourceUs;            // 원본 길이(영상)
        long trimStartUs, trimEndUs;
        long photoUs = DEFAULT_PHOTO_US;
        int transition = TR_NONE; // 이 클립으로 들어올 때의 장면 전환
        boolean kenBurns = true;  // 사진: 천천히 확대
        long modified;            // 정렬용(파일 수정 시각)
        final List<TextItem> texts = new ArrayList<>();
        final List<Sticker> stickers = new ArrayList<>();

        long durationUs() {
            if (type == PHOTO) return photoUs;
            return Math.max(100_000, trimEndUs - trimStartUs);
        }

        long textEnd(TextItem t) {
            long d = durationUs();
            return t.endUs < 0 ? d : Math.min(d, t.endUs);
        }

        long stickerEnd(Sticker s) {
            long d = durationUs();
            return s.endUs < 0 ? d : Math.min(d, s.endUs);
        }
    }

    static final class Sfx {
        Uri uri;
        String name;
        long atUs;
        float volume = 1f;
    }

    // 출력 설정
    boolean portrait;
    boolean fill = true;
    int filter;
    boolean letterbox;        // 영화 화면비(2.39:1) 검은 띠
    String title = "";
    /** 썸네일: 배경 장면(uri, trimStartUs=장면 시각) + 글자·스티커. 없으면 null. */
    Clip thumb;
    int thumbFilter = 1;          // 0 원본, 1 선명하게, 2 아주 선명, 3 흑백
    boolean thumbPortrait;
    int titleFont = 0;
    int titleColor = 0;
    int titleStyle = TextOverlay.STYLE_SHADOW;
    boolean titleTyping = true;
    // 소리
    Uri bgm;
    String bgmName;
    float bgmVolume = 0.5f;
    float originalVolume = 1f;
    final List<Sfx> sfx = new ArrayList<>();

    final List<Clip> clips = new ArrayList<>();

    long totalUs() {
        long t = 0;
        for (Clip c : clips) t += c.durationUs();
        return t;
    }

    long clipStartUs(int index) {
        long t = 0;
        for (int i = 0; i < index && i < clips.size(); i++) t += clips.get(i).durationUs();
        return t;
    }

    // ---------------- 저장 ----------------

    private static File file(Context c) {
        return new File(c.getFilesDir(), "vlog_project.json");
    }

    void save(Context context) {
        try {
            byte[] data = toJson().toString().getBytes(StandardCharsets.UTF_8);
            File tmp = new File(context.getFilesDir(), "vlog_project.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(file(context));
        } catch (Exception e) {
            Log.w("Project", "save failed", e);
        }
    }

    static Project load(Context context) {
        File f = file(context);
        if (!f.exists()) return new Project();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int read = 0;
            while (read < data.length) {
                int n = in.read(data, read, data.length - read);
                if (n < 0) break;
                read += n;
            }
            return fromJson(new JSONObject(new String(data, 0, read, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            Log.w("Project", "load failed", e);
            return new Project();
        }
    }

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("portrait", portrait).put("fill", fill).put("filter", filter).put("letterbox", letterbox);
        o.put("title", title).put("titleFont", titleFont).put("titleColor", titleColor)
                .put("titleStyle", titleStyle).put("titleTyping", titleTyping);
        if (bgm != null) o.put("bgm", bgm.toString()).put("bgmName", bgmName);
        o.put("bgmVolume", bgmVolume).put("originalVolume", originalVolume);
        JSONArray sa = new JSONArray();
        for (Sfx s : sfx) {
            sa.put(new JSONObject().put("uri", s.uri.toString()).put("name", s.name)
                    .put("at", s.atUs).put("volume", s.volume));
        }
        o.put("sfx", sa);
        JSONArray ca = new JSONArray();
        for (Clip c : clips) ca.put(clipToJson(c));
        if (thumb != null) o.put("thumb", clipToJson(thumb).put("thumbFilter", thumbFilter).put("thumbPortrait", thumbPortrait));
        o.put("clips", ca);
        return o;
    }

    static Project fromJson(JSONObject o) {
        Project p = new Project();
        p.portrait = o.optBoolean("portrait");
        p.fill = o.optBoolean("fill", true);
        p.filter = o.optInt("filter");
        p.letterbox = o.optBoolean("letterbox");
        p.title = o.optString("title");
        p.titleFont = o.optInt("titleFont");
        p.titleColor = o.optInt("titleColor");
        p.titleStyle = o.optInt("titleStyle");
        p.titleTyping = o.optBoolean("titleTyping", true);
        if (o.has("bgm")) {
            p.bgm = Uri.parse(o.optString("bgm"));
            p.bgmName = o.optString("bgmName");
        }
        p.bgmVolume = (float) o.optDouble("bgmVolume", 0.5);
        p.originalVolume = (float) o.optDouble("originalVolume", 1.0);
        JSONArray sa = o.optJSONArray("sfx");
        for (int i = 0; sa != null && i < sa.length(); i++) {
            JSONObject so = sa.optJSONObject(i);
            Sfx s = new Sfx();
            s.uri = Uri.parse(so.optString("uri"));
            s.name = so.optString("name");
            s.atUs = so.optLong("at");
            s.volume = (float) so.optDouble("volume", 1.0);
            p.sfx.add(s);
        }
        JSONArray ca = o.optJSONArray("clips");
        for (int i = 0; ca != null && i < ca.length(); i++) p.clips.add(clipFromJson(ca.optJSONObject(i)));
        JSONObject th = o.optJSONObject("thumb");
        if (th != null) {
            p.thumb = clipFromJson(th);
            p.thumbFilter = th.optInt("thumbFilter", 1);
            p.thumbPortrait = th.optBoolean("thumbPortrait");
        }
        return p;
    }

    static JSONObject clipToJson(Clip c) throws JSONException {
        JSONObject co = new JSONObject();
        co.put("type", c.type).put("uri", c.uri.toString()).put("source", c.sourceUs)
                .put("trimStart", c.trimStartUs).put("trimEnd", c.trimEndUs).put("photo", c.photoUs)
                .put("transition", c.transition).put("kenBurns", c.kenBurns).put("modified", c.modified);
        JSONArray ta = new JSONArray();
        for (TextItem t : c.texts) {
            ta.put(new JSONObject().put("text", t.text).put("start", t.startUs).put("end", t.endUs)
                    .put("font", t.font).put("size", t.size).put("color", t.color).put("style", t.style)
                    .put("x", t.x).put("y", t.y).put("typing", t.typing).put("ai", t.ai)
                    .put("kind", t.kind).put("scale", t.scale));
        }
        co.put("texts", ta);
        JSONArray st = new JSONArray();
        for (Sticker s : c.stickers) {
            st.put(new JSONObject().put("uri", s.uri.toString()).put("x", s.x).put("y", s.y)
                    .put("scale", s.scale).put("start", s.startUs).put("end", s.endUs));
        }
        co.put("stickers", st);
        return co;
    }

    static Clip clipFromJson(JSONObject co) {
        Clip c = new Clip();
        c.type = co.optInt("type");
        c.uri = Uri.parse(co.optString("uri"));
        c.sourceUs = co.optLong("source");
        c.trimStartUs = co.optLong("trimStart");
        c.trimEndUs = co.optLong("trimEnd", c.sourceUs);
        c.photoUs = co.optLong("photo", DEFAULT_PHOTO_US);
        c.transition = co.optInt("transition");
        c.kenBurns = co.optBoolean("kenBurns", true);
        c.modified = co.optLong("modified");
        JSONArray ta = co.optJSONArray("texts");
        for (int j = 0; ta != null && j < ta.length(); j++) {
            JSONObject to = ta.optJSONObject(j);
            TextItem t = new TextItem();
            t.text = to.optString("text");
            t.startUs = to.optLong("start");
            t.endUs = to.optLong("end", -1);
            t.font = to.optInt("font");
            t.size = to.optInt("size", 1);
            t.color = to.optInt("color");
            t.style = to.optInt("style");
            t.x = (float) to.optDouble("x", 0.5);
            t.y = (float) to.optDouble("y", 0.85);
            t.typing = to.optBoolean("typing", true);
            t.ai = to.optBoolean("ai");
            t.kind = to.optInt("kind");
            if (t.style == TextOverlay.STYLE_PENCIL) {   // 옛 '연필' 꾸미기 → 연필 글꼴
                t.style = TextOverlay.STYLE_SHADOW;
                t.font = VlogFonts.PENCIL;
            }
            t.scale = (float) to.optDouble("scale", 1.0);
            c.texts.add(t);
        }
        JSONArray st = co.optJSONArray("stickers");
        for (int j = 0; st != null && j < st.length(); j++) {
            JSONObject so = st.optJSONObject(j);
            Sticker s = new Sticker();
            s.uri = Uri.parse(so.optString("uri"));
            s.x = (float) so.optDouble("x", 0.75);
            s.y = (float) so.optDouble("y", 0.3);
            s.scale = (float) so.optDouble("scale", 0.3);
            s.startUs = so.optLong("start");
            s.endUs = so.optLong("end", -1);
            c.stickers.add(s);
        }
        return c;
    }

    /** 편집 화면들이 같은 프로젝트를 공유한다. */
    private static Project current;

    static synchronized Project current(Context context) {
        if (current == null) current = load(context.getApplicationContext());
        return current;
    }

    Project deepCopy() {
        try {
            return fromJson(toJson());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static synchronized void replaceCurrent(Context context, Project p) {
        current = p;
        p.save(context.getApplicationContext());
    }
}
