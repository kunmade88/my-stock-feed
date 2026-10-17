#!/data/data/com.termux/files/usr/bin/bash
# 갤럭시 스크린샷 폴더의 새 파일을 GitHub 저장소 images/ 로 올립니다. (Termux에서 실행)
# 설정은 ~/.screenshot_sync.env 에 둡니다. 설치 방법은 README.md 참고.
set -euo pipefail

source "$HOME/.screenshot_sync.env"   # GITHUB_TOKEN, REPO 등
SRC_DIR="${SRC_DIR:-$HOME/storage/dcim/Screenshots}"
EXCLUDE_APPS="${EXCLUDE_APPS:-}"       # 올리지 않을 앱 (파일명 기준), 예: "KakaoBank|Toss|Samsung Pay"
STATE="$HOME/.screenshot_synced"       # 이미 올린 파일 목록
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# 최초 실행: 기존 스크린샷을 전부 올리지 않도록 최근 BACKFILL_DAYS일 것만 대상으로 남김
if [ ! -f "$STATE" ]; then
  find "$SRC_DIR" -maxdepth 1 -type f -mtime +"${BACKFILL_DAYS:-7}" -printf '%f\n' > "$STATE"
fi

uploaded=0
while IFS= read -r -d '' file; do
  name="$(basename "$file")"
  grep -qxF "$name" "$STATE" && continue
  if [ -n "$EXCLUDE_APPS" ] && echo "$name" | grep -qE "$EXCLUDE_APPS"; then
    echo "$name" >> "$STATE"; continue
  fi

  # 용량 절약: ImageMagick이 있으면 가로 1080px, JPEG로 줄여서 올림
  out="$TMP/${name%.*}.jpg"
  if command -v magick >/dev/null; then
    magick "$file" -resize '1080x>' -quality 80 "$out"
  else
    out="$TMP/$name"; cp "$file" "$out"
  fi

  { printf '{"message":"Upload screenshot %s","content":"' "$(basename "$out")"
    base64 -w0 "$out"
    printf '"}'; } > "$TMP/body.json"

  status=$(curl -s -o "$TMP/resp.json" -w '%{http_code}' -X PUT \
    -H "Authorization: Bearer $GITHUB_TOKEN" -H "Accept: application/vnd.github+json" \
    --data @"$TMP/body.json" \
    "https://api.github.com/repos/$REPO/contents/images/$(basename "$out")")

  # 201: 업로드됨, 422: 같은 이름이 이미 있음 → 둘 다 완료로 처리
  if [ "$status" = 201 ] || [ "$status" = 422 ]; then
    echo "$name" >> "$STATE"; uploaded=$((uploaded + 1))
  else
    echo "업로드 실패 ($status): $name" >&2; head -c 300 "$TMP/resp.json" >&2; echo >&2
  fi
done < <(find "$SRC_DIR" -maxdepth 1 -type f \( -iname '*.jpg' -o -iname '*.jpeg' -o -iname '*.png' \) -print0)

echo "$(date '+%F %T') 업로드 ${uploaded}개"
