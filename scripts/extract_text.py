"""images/ 폴더의 스크린샷에서 텍스트를 추출해 texts.json / TEXTS.md 로 정리합니다.

이미 추출한 이미지는 건너뛰므로 몇 번을 실행해도 안전합니다.
필요: pip install anthropic, 환경변수 ANTHROPIC_API_KEY
"""
import base64
import json
import sys
from pathlib import Path

import anthropic

ROOT = Path(__file__).resolve().parent.parent
IMAGES_DIR = ROOT / "images"
TEXTS_JSON = ROOT / "texts.json"
TEXTS_MD = ROOT / "TEXTS.md"

MEDIA_TYPES = {".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png",
               ".webp": "image/webp", ".gif": "image/gif"}

SCHEMA = {
    "type": "object",
    "additionalProperties": False,
    "required": ["date", "title", "summary", "sections", "keywords", "full_text"],
    "properties": {
        "date": {"type": "string", "description": "이미지에 적힌 날짜 (YYYY-MM-DD), 없으면 빈 문자열"},
        "title": {"type": "string", "description": "이미지 제목 (예: 오늘의 주도섹터)"},
        "summary": {"type": "string", "description": "핵심 내용 1~2문장 요약"},
        "sections": {
            "type": "array",
            "items": {
                "type": "object",
                "additionalProperties": False,
                "required": ["heading", "note", "items"],
                "properties": {
                    "heading": {"type": "string", "description": "섹터/항목명"},
                    "note": {"type": "string", "description": "부제·이유·코멘트"},
                    "items": {"type": "array", "items": {"type": "string"},
                              "description": "종목명(등락률) 등 개별 항목, 이미지 표기 그대로"},
                },
            },
        },
        "keywords": {"type": "array", "items": {"type": "string"},
                     "description": "검색용 키워드 (섹터명, 종목명 등)"},
        "full_text": {"type": "string", "description": "워터마크를 제외한 이미지 속 모든 텍스트"},
    },
}

PROMPT = """주식 정보 스크린샷입니다. 이미지 속 텍스트를 빠짐없이 정확하게 옮겨 적고 구조화하세요.
- 종목명, 숫자, 퍼센트, '상한가' 같은 표기는 이미지에 적힌 그대로 옮깁니다. 추측해서 고치지 마세요.
- 배경 워터마크나 로고는 제외합니다.
- 섹터·카드·표처럼 묶음이 있으면 sections로 나누고, 없으면 내용 단위로 나눕니다."""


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
    return json.loads(text)


def write_markdown(texts: dict) -> None:
    lines = ["# 스크린샷 텍스트 모음", "", "> 자동 생성 파일입니다. 최신 순 정렬.", ""]
    for image, t in sorted(texts.items(), reverse=True):
        lines.append(f"## {t.get('date') or Path(image).stem} · {t.get('title', '')}")
        lines.append("")
        if t.get("summary"):
            lines += [f"**요약:** {t['summary']}", ""]
        for s in t.get("sections", []):
            note = f" — {s['note']}" if s.get("note") else ""
            lines.append(f"- **{s['heading']}**{note}")
            lines += [f"  - {item}" for item in s.get("items", [])]
        if t.get("keywords"):
            lines += ["", "`" + "` `".join(t["keywords"]) + "`"]
        lines += ["", f"원본: [{image}]({image})", "", "---", ""]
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
