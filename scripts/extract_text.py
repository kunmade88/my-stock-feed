"""images/ 폴더의 스크린샷을 읽어 내용을 정리하고 texts.json / TEXTS.md 를 만듭니다.

이미 정리한 이미지는 건너뛰므로 몇 번을 실행해도 안전합니다.
필요: pip install anthropic, 환경변수 ANTHROPIC_API_KEY
"""
import base64
import json
import re
import sys
from datetime import datetime, timedelta
from pathlib import Path

import anthropic

ROOT = Path(__file__).resolve().parent.parent
IMAGES_DIR = ROOT / "images"
TEXTS_JSON = ROOT / "texts.json"
TEXTS_MD = ROOT / "TEXTS.md"

MEDIA_TYPES = {".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png",
               ".webp": "image/webp", ".gif": "image/gif"}

CATEGORIES = ["업무/R&D", "주식/투자", "쇼핑", "학습/영어", "생활/레시피", "장소/여행", "대화/메시지", "기타"]
TODO_DAYS = 14  # 할 일 목록에 보여줄 기간

SCHEMA = {
    "type": "object",
    "additionalProperties": False,
    "required": ["category", "title", "summary", "key_points", "action_items", "sections", "keywords", "full_text"],
    "properties": {
        "category": {"type": "string", "enum": CATEGORIES},
        "title": {"type": "string", "description": "내용을 알아볼 수 있는 짧은 제목 (20자 이내)"},
        "summary": {"type": "string", "description": "왜 이걸 캡처했을지 드러나는 1~2문장 요약"},
        "key_points": {"type": "array", "items": {"type": "string"},
                       "description": "나중에 다시 볼 가치가 있는 핵심 정보 (가격, 날짜, 수치, 이름, 주소 등) 최대 5개"},
        "action_items": {"type": "array", "items": {"type": "string"},
                         "description": "캡처 내용에서 드러나는 할 일 (구매, 회신, 예약, 마감 등). 없으면 빈 배열"},
        "sections": {
            "type": "array",
            "description": "표·카드·목록처럼 묶음 구조가 있을 때만 사용. 없으면 빈 배열",
            "items": {
                "type": "object",
                "additionalProperties": False,
                "required": ["heading", "note", "items"],
                "properties": {
                    "heading": {"type": "string"},
                    "note": {"type": "string"},
                    "items": {"type": "array", "items": {"type": "string"}},
                },
            },
        },
        "keywords": {"type": "array", "items": {"type": "string"}, "description": "검색용 키워드"},
        "full_text": {"type": "string", "description": "워터마크·상태표시줄을 제외한 이미지 속 모든 텍스트"},
    },
}

PROMPT = """휴대폰 스크린샷입니다. 사용자는 스크린샷을 찍어두고 다시 보지 않는 경우가 많아서,
나중에 이 정리만 보고도 무엇이었는지 알 수 있게 만드는 것이 목적입니다.
- 숫자, 가격, 날짜, 이름, 종목명 같은 정보는 이미지에 적힌 그대로 옮깁니다. 추측해서 고치지 마세요.
- 상태표시줄(시간, 배터리), 배경 워터마크, 광고는 제외합니다.
- 할 일은 이미지에서 실제로 드러나는 것만 적습니다."""

# 갤럭시 파일명 예: Screenshot_20261017_093012_KakaoTalk.jpg
FILENAME_RE = re.compile(r"(\d{8})[_-](\d{6})(?:[_-]([^.]+))?")


def parse_filename(name: str) -> tuple[str, str]:
    """파일명에서 (캡처 시각 'YYYY-MM-DD HH:MM', 앱 이름)을 꺼냅니다."""
    m = FILENAME_RE.search(name)
    if not m:
        return "", ""
    try:
        captured = datetime.strptime(m.group(1) + m.group(2), "%Y%m%d%H%M%S").strftime("%Y-%m-%d %H:%M")
    except ValueError:
        return "", ""
    return captured, m.group(3) or ""


def extract(client: anthropic.Anthropic, image_path: Path) -> dict:
    media_type = MEDIA_TYPES[image_path.suffix.lower()]
    data = base64.standard_b64encode(image_path.read_bytes()).decode("utf-8")
    response = client.beta.messages.create(
        model="claude-opus-5-5",
        max_tokens=16000,
        betas=["server-side-fallback-2026-07-01"],
        fallbacks="default",
        output_config={"effort": "medium",
                       "format": {"type": "json_schema", "schema": SCHEMA}},
        messages=[{
            "role": "user",
            "content": [
                {"type": "image", "source": {"type": "base64", "media_type": media_type, "data": data}},
                {"type": "text", "text": PROMPT},
            ],
        }],
    )
    if response.stop_reason != "end_turn":
        raise RuntimeError(f"추출 실패 (stop_reason={response.stop_reason})")
    text = next(b.text for b in response.content if b.type == "text")
    result = json.loads(text)
    result["captured_at"], result["source_app"] = parse_filename(image_path.name)
    if not result["captured_at"]:
        result["captured_at"] = datetime.now().strftime("%Y-%m-%d %H:%M")
    return result


def entry_md(image: str, t: dict) -> list[str]:
    app = f" · {t['source_app']}" if t.get("source_app") else ""
    lines = [f"### {t.get('title', '')}", "",
             f"🕒 {t.get('captured_at', '')}{app}", "",
             f'<img src="{image}" width="240">', ""]
    if t.get("summary"):
        lines += [t["summary"], ""]
    lines += [f"- {p}" for p in t.get("key_points", [])]
    for s in t.get("sections", []):
        note = f" — {s['note']}" if s.get("note") else ""
        lines.append(f"- **{s['heading']}**{note}")
        lines += [f"  - {item}" for item in s.get("items", [])]
    if t.get("action_items"):
        lines += [""] + [f"- [ ] {a}" for a in t["action_items"]]
    if t.get("keywords"):
        lines += ["", "`" + "` `".join(t["keywords"]) + "`"]
    return lines + [""]


def write_markdown(texts: dict) -> None:
    entries = sorted(texts.items(), key=lambda kv: kv[1].get("captured_at", ""), reverse=True)
    cutoff = (datetime.now() - timedelta(days=TODO_DAYS)).strftime("%Y-%m-%d")

    lines = ["# 📸 스크린샷 정리함", "",
             f"> 자동 생성 파일입니다. 총 {len(entries)}장 · 최신 순", ""]

    todos = [(t, a) for _, t in entries if t.get("captured_at", "") >= cutoff for a in t.get("action_items", [])]
    lines += [f"## ✅ 할 일 (최근 {TODO_DAYS}일)", ""]
    lines += [f"- [ ] {a} — _{t.get('title', '')}, {t.get('captured_at', '')[:10]}_" for t, a in todos] or ["없음"]
    lines.append("")

    counts = {c: sum(1 for _, t in entries if t.get("category") == c) for c in CATEGORIES}
    lines += ["## 📂 카테고리", "", " · ".join(f"{c} {n}" for c, n in counts.items() if n), ""]

    for c in CATEGORIES:
        items = [(img, t) for img, t in entries if t.get("category") == c]
        if not items:
            continue
        lines += ["---", "", f"## {c} ({len(items)})", ""]
        for img, t in items:
            lines += entry_md(img, t)

    TEXTS_MD.write_text("\n".join(lines), encoding="utf-8")


def main() -> int:
    texts = json.loads(TEXTS_JSON.read_text(encoding="utf-8")) if TEXTS_JSON.exists() else {}
    pending = [p for p in sorted(IMAGES_DIR.iterdir())
               if p.suffix.lower() in MEDIA_TYPES and f"images/{p.name}" not in texts]
    print(f"새 이미지 {len(pending)}개")

    client = anthropic.Anthropic() if pending else None
    failed = 0
    for path in pending:
        key = f"images/{path.name}"
        try:
            texts[key] = extract(client, path)
            print(f"  ✓ {key}")
        except (anthropic.APIError, RuntimeError, json.JSONDecodeError) as e:
            failed += 1
            print(f"  ✗ {key}: {e}", file=sys.stderr)
        # 중간에 실패해도 성공한 결과는 남도록 매번 저장
        TEXTS_JSON.write_text(json.dumps(texts, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    write_markdown(texts)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
