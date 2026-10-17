# 📸 스크린샷 정리함

갤럭시에서 찍은 스크린샷을 자동으로 올리고, Claude가 내용을 읽어 **카테고리 · 요약 · 핵심 정보 · 할 일**로 정리합니다.

👉 **정리 결과는 [TEXTS.md](TEXTS.md)에서 봅니다.** (GitHub 앱에서 즐겨찾기 해두면 편합니다)

```
갤럭시 스크린샷 ──(Termux, 1시간마다)──▶ images/ ──(GitHub Action)──▶ TEXTS.md
```

---

## 처음 한 번만 하는 설정

### 0. 저장소를 비공개로 전환 (가장 먼저!)
Settings → General → 맨 아래 Danger Zone → **Change visibility → Make private**

> 공개 상태에서 폰 동기화를 켜면 모든 스크린샷이 인터넷에 공개됩니다.

### 1. Claude API 키 등록
1. https://console.anthropic.com 에서 API 키 발급
2. 저장소 Settings → Secrets and variables → Actions → **New repository secret**
   - Name: `ANTHROPIC_API_KEY` / Secret: 발급받은 키

### 2. GitHub 토큰 발급 (폰 업로드용)
GitHub → Settings → Developer settings → Personal access tokens → **Fine-grained tokens → Generate new token**
- Repository access: **Only select repositories → my-stock-feed**
- Permissions → Repository permissions → **Contents: Read and write**
- 만료일은 1년 정도로. 만료되면 새로 발급해 4단계의 `GITHUB_TOKEN`만 바꾸면 됩니다.

### 3. 폰에 앱 설치 (F-Droid에서)
Play 스토어 버전은 업데이트가 끊겨 있으니 **F-Droid**(https://f-droid.org)에서 설치합니다.
- **Termux**
- **Termux:API** (자동 실행용)

설치 후 *설정 → 애플리케이션 → Termux / Termux:API → 배터리 → 제한 없음* 으로 바꿔야 백그라운드 실행이 끊기지 않습니다.

### 4. Termux에서 아래를 그대로 붙여넣기
```bash
pkg update -y && pkg install -y curl termux-api imagemagick
termux-setup-storage        # 저장공간 권한 허용 팝업에서 '허용'
curl -fsSL -H "Authorization: Bearer 여기에_토큰" \
  -H "Accept: application/vnd.github.raw" \
  https://api.github.com/repos/kunmade88/my-stock-feed/contents/android/sync_screenshots.sh \
  -o ~/sync_screenshots.sh && chmod +x ~/sync_screenshots.sh
cat > ~/.screenshot_sync.env <<'EOF'
GITHUB_TOKEN=여기에_토큰
REPO=kunmade88/my-stock-feed
EXCLUDE_APPS="KakaoBank|Toss|Samsung Pay|NH|KB|Shinhan"
BACKFILL_DAYS=7
EOF
~/sync_screenshots.sh       # 한 번 직접 실행해서 '업로드 N개'가 나오는지 확인
termux-job-scheduler --script ~/sync_screenshots.sh --period-ms 3600000 --persisted true
```

- `EXCLUDE_APPS`: 파일명에 이 앱 이름이 들어간 스크린샷은 올리지 않습니다. (갤럭시는 `Screenshot_날짜_시간_앱이름.jpg` 형식)
- `BACKFILL_DAYS`: 처음 실행할 때 최근 며칠 치를 올릴지. 기존 스크린샷을 전부 올리면 비용이 커지니 작게 시작하세요.
- 사진은 가로 1080px JPEG로 줄여서 올립니다 (장당 약 0.1~0.3MB).

---

## 구성 파일
| 파일 | 역할 |
|---|---|
| `android/sync_screenshots.sh` | 폰에서 새 스크린샷을 GitHub에 업로드 |
| `scripts/extract_text.py` | 새 이미지를 Claude로 읽어 정리 |
| `.github/workflows/extract-text.yml` | 이미지가 올라오면 위 스크립트를 자동 실행 |
| `texts.json` | 정리 결과 원본 데이터 |
| `TEXTS.md` | 사람이 보는 정리 문서 (자동 생성) |

## 비용 (추정)
Claude API 기준 이미지 1장당 약 40~70원. 하루 10장이면 월 1.5~2만 원 정도로 예상합니다.
실제 사용량은 console.anthropic.com → Usage 에서 확인하고, 필요하면 월 한도를 걸어두세요.
