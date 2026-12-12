# DualFrame Camera

한 번 촬영으로 **16:9 가로 영상과 9:16 세로 영상을 동시에** 저장하는 안드로이드 카메라 앱.

## 설치
GitHub 저장소의 **Releases → `DualFrame (latest build)` → `DualFrame.apk`** 를 폰 브라우저에서 받아 설치.
`DualFrameCamera/` 아래를 수정해 push하면 GitHub Actions가 자동으로 다시 빌드한다.

## 사용
- **결과 보기**(기본): 저장될 16:9·9:16 영상을 한 화면에 같은 배율로 보여준다. 왼쪽 아래 버튼으로 **원본 보기**(원본 전체 + 노란 16:9 / 하늘색 9:16 테두리)와 전환.
- **필터**: 화면을 좌우로 밀거나 오른쪽 아래 버튼을 누른다. 원본 · 맛있게 · 따뜻한 오후 · 카페 · 청량 · 골든아워 · 시네마 · 필름 · 빈티지 · 흑백. 필터는 두 영상에 그대로 입혀져 저장된다.
- 카메라 프레임이 3초 이상 끊기면 자동으로 다시 연결한다.
- 폰을 세로·가로 어느 쪽으로 들어도 된다. 녹화 시작 순간의 방향으로 고정된다.
- 저장 위치: `Movies/DualFrame/DualFrame_날짜_16x9.mp4`, `..._9x16.mp4`

## 구조
| 파일 | 역할 |
|---|---|
| `CameraController` | Camera2 후면 카메라 → SurfaceTexture (4:3 최대 3264×2448, 30fps) |
| `Pipeline` | GL 스레드. 프레임 하나를 미리보기 + 인코더 2개에 각각 크롭해서 그림 |
| `FrameGeometry` | 기기 회전을 반영한 가운데 크롭 좌표, 결과 보기 배치 계산 |
| `Filters` | 감성 필터 프리셋(노출·대비·채도·색온도·스플릿톤·페이드·비네팅·그레인) |
| `VideoEncoder` | H.264 1920×1080 / 1080×1920, 12Mbps |
| `AudioCapture` | AAC 48kHz 하나를 두 파일에 같이 기록 |
| `MuxerSink` | mp4 저장 (MediaStore) |
| `DualRecorder` | 녹화 한 번의 수명 관리 |
