package com.max.dualframe;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * AI 자동편집: 클립마다 대표 장면을 뽑아 Claude에게 보내고, 순서·자르기·자막·제목·필터·전환을 담은
 * 편집안(JSON)을 받아 프로젝트에 적용한다.
 *
 * 공식 Java SDK는 jar가 수십 MB라 휴대폰 앱 용량을 크게 늘리므로, 같은 Messages API를 HTTP로 직접 호출한다.
 */
final class AiEditor {
    interface Progress {
        void onStatus(String status);
    }

    static final class Result {
        final Project project;
        final String message;

        Result(Project project, String message) {
            this.project = project;
            this.message = message;
        }
    }

    static final class AiException extends Exception {
        AiException(String message) {
            super(message);
        }
    }

    private static final String TAG = "AiEditor";
    private static final String ENDPOINT = "https://api.anthropic.com/v1/messages";
    private static final String MODEL = "claude-opus-5-6";
    private static final int MAX_IMAGES = 60;
    private static final int FRAME_SIDE = 512;
    private static final String[] POSITIONS = {"top", "middle", "bottom"};

    private AiEditor() {}

    static Result run(Context context, Project original, String apiKey, String wish, Progress progress)
            throws AiException {
        if (original.clips.isEmpty()) throw new AiException("먼저 영상이나 사진을 추가하세요");
        Project p = original.deepCopy();

        // 1) 장면 뽑기
        int perClip = Math.max(1, Math.min(3, MAX_IMAGES / p.clips.size()));
        JSONArray content = new JSONArray();
        StringBuilder list = new StringBuilder();
        SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA);
        try {
            for (int i = 0; i < p.clips.size(); i++) {
                progress.onStatus("장면 분석 준비 중… (" + (i + 1) + "/" + p.clips.size() + ")");
                Project.Clip c = p.clips.get(i);
                boolean video = c.type == Project.Clip.VIDEO;
                list.append("- 클립 ").append(i).append(": ").append(video ? "영상" : "사진");
                if (video) list.append(String.format(Locale.US, ", 길이 %.1f초", c.sourceUs / 1e6));
                if (c.modified > 0) list.append(", 촬영 ").append(df.format(new Date(c.modified)));
                list.append('\n');
                List<String> frames = video ? videoFrames(context, c, perClip) : photoFrame(context, c);
                content.put(new JSONObject().put("type", "text").put("text", "클립 " + i
                        + (video ? " (영상, 시간순 장면 " + frames.size() + "장)" : " (사진)")));
                for (String b64 : frames) {
                    content.put(new JSONObject().put("type", "image").put("source", new JSONObject()
                            .put("type", "base64").put("media_type", "image/jpeg").put("data", b64)));
                }
            }
            content.put(new JSONObject().put("type", "text").put("text", instructions(list.toString(), wish)));
        } catch (JSONException e) {
            throw new AiException("요청을 만들지 못했습니다: " + e.getMessage());
        }

        // 2) 요청
        progress.onStatus("AI가 편집안을 만드는 중… (보통 20~60초)");
        JSONObject plan = request(apiKey, content);

        // 3) 적용
        try {
            return new Result(p, apply(p, plan));
        } catch (JSONException e) {
            throw new AiException("AI 응답을 해석하지 못했습니다: " + e.getMessage());
        }
    }

    private static String instructions(String clipList, String wish) {
        StringBuilder sb = new StringBuilder();
        sb.append("위 장면들은 휴대폰으로 찍은 일상 브이로그 소재입니다. 유튜브·인스타그램에 올릴 짧은 브이로그로 다듬는 편집안을 만들어 주세요.\n\n")
                .append("클립 목록:\n").append(clipList).append('\n')
                .append("편집 원칙:\n")
                .append("- 기본은 촬영 시간순. 이야기 흐름이 더 좋아지면 순서를 바꿔도 됩니다.\n")
                .append("- 흔들리거나 초점이 나가거나 거의 같은 장면이 겹치는 클립은 keep=false로 빼 주세요. 단, 절반 넘게 빼지는 마세요.\n")
                .append("- 영상은 지루한 앞뒤를 잘라 핵심만 남기세요(보통 클립당 2~6초). trim_start/trim_end는 초 단위, 0 이상 영상 길이 이하.\n")
                .append("- 사진은 trim_start=0, trim_end=화면에 보일 시간(2~4초).\n")
                .append("- caption은 그 장면에 붙일 짧은 자막(15자 안팎, 담백한 일기체). 자막이 필요 없는 장면은 빈 문자열. 영어를 섞어도 좋습니다.\n")
                .append("- title은 영상 첫머리에 타자기처럼 찍힐 제목(한글과 짧은 영문을 함께 써도 좋음).\n")
                .append("- filter는 전체 분위기에 가장 맞는 것 하나. 음식은 '맛있게'·'따뜻한 오후', 풍경은 '청량'·'골든아워', 감성은 '필름'·'카페', 영화 같은 분위기는 '시네마'.\n")
                .append("- transition은 그 클립으로 넘어올 때의 전환. 첫 클립은 '없음'. 너무 다양하게 섞지 말고 1~2종으로 일관되게.\n")
                .append("- cinematic은 영화 같은 화면비(위아래 검은 띠)가 어울리면 true.\n")
                .append("- music_mood는 어울리는 배경음악 분위기를 한 줄로(예: '잔잔한 어쿠스틱 기타').\n");
        if (wish != null && !wish.trim().isEmpty()) {
            sb.append("\n사용자 요청(가장 우선): ").append(wish.trim()).append('\n');
        }
        return sb.toString();
    }

    private static JSONObject schema() throws JSONException {
        JSONArray filterNames = new JSONArray();
        for (Filters.Filter f : Filters.ALL) filterNames.put(f.name);
        JSONObject clip = new JSONObject()
                .put("type", "object")
                .put("additionalProperties", false)
                .put("required", new JSONArray(Arrays.asList("index", "keep", "trim_start", "trim_end", "caption",
                        "caption_position", "transition")))
                .put("properties", new JSONObject()
                        .put("index", new JSONObject().put("type", "integer"))
                        .put("keep", new JSONObject().put("type", "boolean"))
                        .put("trim_start", new JSONObject().put("type", "number"))
                        .put("trim_end", new JSONObject().put("type", "number"))
                        .put("caption", new JSONObject().put("type", "string"))
                        .put("caption_position", new JSONObject().put("type", "string")
                                .put("enum", new JSONArray(Arrays.asList(POSITIONS))))
                        .put("transition", new JSONObject().put("type", "string")
                                .put("enum", new JSONArray(Arrays.asList(Project.TRANSITIONS)))));
        return new JSONObject()
                .put("type", "object")
                .put("additionalProperties", false)
                .put("required", new JSONArray(Arrays.asList("title", "filter", "cinematic", "music_mood", "clips")))
                .put("properties", new JSONObject()
                        .put("title", new JSONObject().put("type", "string"))
                        .put("filter", new JSONObject().put("type", "string").put("enum", filterNames))
                        .put("cinematic", new JSONObject().put("type", "boolean"))
                        .put("music_mood", new JSONObject().put("type", "string"))
                        .put("clips", new JSONObject().put("type", "array").put("items", clip)));
    }

    private static JSONObject request(String apiKey, JSONArray content) throws AiException {
        boolean withFallbacks = true;
        for (int attempt = 0; attempt < 3; attempt++) {
            JSONObject body;
            try {
                body = new JSONObject()
                        .put("model", MODEL)
                        .put("max_tokens", 16000)
                        .put("output_config", new JSONObject()
                                .put("effort", "medium")
                                .put("format", new JSONObject().put("type", "json_schema").put("schema", schema())))
                        .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", content)));
                if (withFallbacks) body.put("fallbacks", "default");
            } catch (JSONException e) {
                throw new AiException(e.getMessage());
            }
            HttpResult r = post(apiKey, body.toString(), withFallbacks);
            if (r.code == 400 && withFallbacks && r.body.contains("fallback")) {
                withFallbacks = false;   // 대체 모델 기능이 막힌 계정이면 빼고 다시
                continue;
            }
            if (r.code != 200) throw new AiException(httpError(r));
            try {
                JSONObject msg = new JSONObject(r.body);
                String stop = msg.optString("stop_reason");
                if ("schema_enforcement_failed".equals(stop)) continue;   // 다시 보내면 성공할 수 있다
                if ("refusal".equals(stop)) throw new AiException("AI가 이 요청을 처리하지 않았습니다. 다른 클립으로 시도해 보세요.");
                if ("max_tokens".equals(stop)) throw new AiException("응답이 너무 길어 잘렸습니다. 클립 수를 줄여 보세요.");
                JSONArray blocks = msg.getJSONArray("content");
                String text = null;
                for (int i = 0; i < blocks.length(); i++) {
                    JSONObject b = blocks.getJSONObject(i);
                    if ("text".equals(b.optString("type"))) text = b.optString("text");
                }
                if (text == null) throw new AiException("AI 응답에 편집안이 없습니다");
                return new JSONObject(text);
            } catch (JSONException e) {
                throw new AiException("AI 응답을 해석하지 못했습니다: " + e.getMessage());
            }
        }
        throw new AiException("AI가 형식에 맞는 편집안을 만들지 못했습니다. 다시 시도해 주세요.");
    }

    private static final class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private static HttpResult post(String apiKey, String json, boolean withFallbacks) throws AiException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout(240_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("content-type", "application/json");
            conn.setRequestProperty("x-api-key", apiKey);
            conn.setRequestProperty("anthropic-version", "2026-10-21");
            if (withFallbacks) conn.setRequestProperty("anthropic-beta", "server-side-fallback-2026-07-01");
            byte[] data = json.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(data);
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            return new HttpResult(code, in == null ? "" : readAll(in));
        } catch (IOException e) {
            Log.w(TAG, "request failed", e);
            throw new AiException("인터넷 연결을 확인해 주세요 (" + e.getClass().getSimpleName() + ")");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = s.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        }
    }

    private static String httpError(HttpResult r) {
        String detail = "";
        try {
            detail = new JSONObject(r.body).getJSONObject("error").optString("message");
        } catch (JSONException ignored) {
        }
        switch (r.code) {
            case 401:
                return "API 키가 올바르지 않습니다. 설정에서 키를 다시 확인해 주세요.";
            case 402:
            case 403:
                return "이 API 키로는 사용할 수 없습니다(결제·권한 확인 필요). " + detail;
            case 413:
                return "보낼 장면이 너무 많습니다. 클립 수를 줄여 보세요.";
            case 429:
                return "요청이 많아 잠시 막혔습니다. 1분 뒤 다시 시도해 주세요.";
            case 529:
            case 503:
                return "AI 서버가 붐빕니다. 잠시 뒤 다시 시도해 주세요.";
            default:
                return "AI 요청 실패 (" + r.code + ") " + detail;
        }
    }

    // ---------------- 적용 ----------------

    private static String apply(Project p, JSONObject plan) throws JSONException {
        List<Project.Clip> before = new ArrayList<>(p.clips);
        List<Project.Clip> after = new ArrayList<>();
        boolean[] used = new boolean[before.size()];
        JSONArray clips = plan.getJSONArray("clips");
        int dropped = 0;
        for (int i = 0; i < clips.length(); i++) {
            JSONObject o = clips.getJSONObject(i);
            int idx = o.getInt("index");
            if (idx < 0 || idx >= before.size() || used[idx]) continue;
            used[idx] = true;
            if (!o.optBoolean("keep", true)) {
                dropped++;
                continue;
            }
            Project.Clip c = before.get(idx);
            double ts = o.optDouble("trim_start", 0), te = o.optDouble("trim_end", 0);
            if (c.type == Project.Clip.VIDEO) {
                long s = clamp((long) (ts * 1e6), 0, c.sourceUs);
                long e = clamp((long) (te * 1e6), 0, c.sourceUs);
                if (e - s >= 500_000) {
                    c.trimStartUs = s;
                    c.trimEndUs = e;
                }
            } else {
                c.photoUs = clamp((long) ((te - ts) * 1e6), 1_500_000, 8_000_000);
            }
            c.transition = indexOf(Project.TRANSITIONS, o.optString("transition"), Project.TR_NONE);
            c.texts.removeIf(t -> t.ai);
            String caption = o.optString("caption").trim();
            if (!caption.isEmpty()) {
                Project.TextItem t = new Project.TextItem();
                t.text = caption;
                t.ai = true;
                t.font = 0;
                t.startUs = 300_000;
                String pos = o.optString("caption_position", "bottom");
                t.y = "top".equals(pos) ? 0.15f : "middle".equals(pos) ? 0.5f : 0.85f;
                c.texts.add(t);
            }
            after.add(c);
        }
        // AI가 빠뜨린 클립은 뒤에 그대로 둔다.
        for (int i = 0; i < before.size(); i++) if (!used[i]) after.add(before.get(i));
        if (after.isEmpty()) after.addAll(before);
        if (!after.isEmpty()) after.get(0).transition = Project.TR_NONE;
        p.clips.clear();
        p.clips.addAll(after);

        String title = plan.optString("title").trim();
        if (!title.isEmpty()) p.title = title;
        String filter = plan.optString("filter");
        for (int i = 0; i < Filters.ALL.length; i++) if (Filters.ALL[i].name.equals(filter)) p.filter = i;
        p.letterbox = plan.optBoolean("cinematic", p.letterbox);
        String mood = plan.optString("music_mood").trim();

        StringBuilder msg = new StringBuilder("AI 편집 완료: 클립 ").append(after.size()).append("개");
        if (dropped > 0) msg.append(" (").append(dropped).append("개 제외)");
        msg.append(String.format(Locale.US, ", 총 %.0f초", p.totalUs() / 1e6));
        msg.append("\n필터: ").append(Filters.ALL[p.filter].name);
        if (p.letterbox) msg.append(" · 영화 화면비");
        if (!mood.isEmpty()) msg.append("\n추천 음악 분위기: ").append(mood);
        return msg.toString();
    }

    private static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int indexOf(String[] arr, String v, int def) {
        for (int i = 0; i < arr.length; i++) if (arr[i].equals(v)) return i;
        return def;
    }

    // ---------------- 장면 추출 ----------------

    private static List<String> videoFrames(Context context, Project.Clip c, int count) {
        List<String> out = new ArrayList<>();
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(context, c.uri);
            for (int k = 0; k < count; k++) {
                long t = c.sourceUs * (2L * k + 1) / (2L * count);
                Bitmap b = r.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, FRAME_SIDE, FRAME_SIDE);
                if (b != null) {
                    out.add(jpeg(b));
                    b.recycle();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "frame extract failed: " + c.uri, e);
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static List<String> photoFrame(Context context, Project.Clip c) {
        List<String> out = new ArrayList<>();
        try {
            Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.getContentResolver(), c.uri),
                    (decoder, info, source) -> {
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                        int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                        float s = FRAME_SIDE / (float) Math.max(w, h);
                        if (s < 1f) decoder.setTargetSize(Math.max(1, Math.round(w * s)), Math.max(1, Math.round(h * s)));
                    });
            out.add(jpeg(b));
            b.recycle();
        } catch (Exception e) {
            Log.w(TAG, "photo load failed: " + c.uri, e);
        }
        return out;
    }

    private static String jpeg(Bitmap b) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 75, bos);
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
    }
}
