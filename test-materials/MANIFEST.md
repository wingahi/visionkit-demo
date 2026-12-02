# visionkit 上层能力测试素材清单

本目录是 `visionkit-demo` 下独立的测试素材目录，覆盖 visionkit 任务层（`visionkit-tasks`）、事件层（`visionkit-events`）和媒体层（`visionkit-media`）的全部上层能力。所有素材均为确定性合成的真实文件（H.264 MP4 / PNG / PDF / TXT），可重复生成。

- 素材根目录：`visionkit-demo/test-materials/`
- 生成器：`com.wgh.visionkit.demo.TestMaterialsGenerator`
- 校验器：`com.wgh.visionkit.demo.MaterialsVerifier`（共 29 条断言）
- Demo 接口：`GET /api/materials`（内部调用同一个校验器）
- 最后一次实测：CLI 与 Demo 接口均为 **29/29 PASS**

---

## 1. 素材与能力对照

### 1.1 视频素材

| 文件 | 内容说明 | 对应能力 | 调用入口 | 预期结果（已实测） |
| --- | --- | --- | --- | --- |
| `videos/walk-a.mp4` | 200×150、10 fps、40 帧。高对比目标先原地驻留约 1 秒，随后向右穿过 x=100 的门禁线；画面含静态纹理点和静态标记 | 视频分析 | `VisionAnalyzer.analyzeVideo` | `kind=video`，`framesProcessed=40`，存在 `changePoints` 工件，`paramsUsed` 含 `tileSize/varThreshold/maxAge/noiseSigma`，事件含 `SPEED_ANOMALY`、`PEAK_COUNT` |
| `videos/walk-a.mp4` | 同上 | 事件层 | `analyzeVideo` + `EventConfig`（zone `gate=(10,40,80,110)`、line `gate-line` 从 (100,0) 到 (100,150) 且 `entryIntoPositiveSide=false`、`dwell(8,8)`、`occupancy(0.02,0.005,3)`） | 事件类型包含 `INTRUSION`、`LOITERING`、`REGION_OCCUPIED`、`REGION_VACANT`、`ENTRY`、`PEAK_COUNT` |
| `videos/walk-a.mp4` | 同上 | 同源物体分组（视频） | `VisionAnalyzer.reidentifyVideo` | `kind=video-reid`，`objects=1`，`groups=1` |
| `videos/walk-a.mp4` + `videos/walk-b.mp4` | B 版目标移动更快，并在画面下方新增一个移动目标 | 两份输入比较（视频） | `VisionAnalyzer.compareVideos` | `mode=video-video`，存在匹配对（`matched=1`），`onlyB=1`，`eventDelta` 非空 |
| `videos/walk-a.mp4` + `videos/walk-b.mp4` | 两个视频分辨率、帧率一致，按帧号对齐 | 序列对齐 | `VisionAnalyzer.compareVideosAligned` | `mode=video-video-aligned`，`ticks=40`，`changes=2`（`ADDED=1`、`REMOVED=1`） |
| `videos/walk-a.mp4` | 同上 | 场景方法·固定摄像头监控 | `VisionScenes.fixedCameraMonitoring` | `status=OK`，`eventCount=10`，`peakTracks=2` |
| `videos/walk-a.mp4` | 同上 | 场景方法·区域安全 | `VisionScenes.zoneSafety` | `status=OK`，事件含 `INTRUSION`、`LOITERING`，`intrusionZonesConfigured=true` |
| `videos/walk-a.mp4` | 同上 | 场景方法·客流与占用 | `VisionScenes.footfallAndOccupancy` | `status=OK`，`lineCounts={gate-line={entry=1, exit=0}}`，`peakCount=1` |
| `videos/walk-a.mp4` | 同上 | 场景方法·摄像头健康 | `VisionScenes.cameraHealth` | `status=OK`，`healthy=true`，`cameraFaults=0` |
| `videos/unsupported-hevc.mp4` | 由 `walk-a.mp4` 复制并将 MP4 sample entry 的 `avc1` 改写为 `hvc1` | 媒体探测（负例） | `MediaInputs.probe` / `MediaCapabilities` | `type=VIDEO`、`decodable=false`、`codec=hvc1`，明确报 “unsupported video codec 'hvc1'” |

### 1.2 图片素材

| 文件 | 内容说明 | 对应能力 | 调用入口 | 预期结果（已实测） |
| --- | --- | --- | --- | --- |
| `images/objects.png` | 160×120，两个同色方块 + 一个异色方块 | 图片分析 | `VisionAnalyzer.analyzeImage` | `kind=image`，存在 `segmentation`、`rpca` 工件，`evidence=4`，`paramsUsed.rpcaThreshold≈19.24` |
| `images/objects.png` | 同上 | 同源物体分组（图片） | `VisionAnalyzer.reidentifyImage` | `kind=image-reid`，`objects=4`，`groups=3`，`multiObjectGroups=1`（两个同色方块归为一组） |
| `images/objects.png` | 同上 | 场景方法·相似物体分组 | `VisionScenes.groupSimilarObjects` | `status=OK`，`multiObjectGroups=1` |
| `images/compare-a.png` | 红方块在 (20,20)，蓝方块在 (100,20) | 两份输入比较（图片 A） | `VisionAnalyzer.compareImages` / `VisionScenes.compareInputs` | `mode=image-image`，`matched=1`，`movedOrDeformed=1`，`onlyB=1`，场景 `status=OK` |
| `images/compare-b.png` | 红方块右移 10 px，蓝方块位置不变，新增绿色方块 | 两份输入比较（图片 B） | 同上 | 同上；绿色方块被报告为 `onlyB`，红方块被报告为 `movedOrDeformed` |
| `images/surface-defect.png` | 200×150 均匀表面 + 深色缺陷块 | 场景方法·表面缺陷检测 | `VisionScenes.inspectSurface` | `status=OK`，`verdict=DEFECT_CANDIDATE`，`defectCount=2`；输入视频时返回 `UNSUPPORTED` |
| `images/page-without-text.png` | 300×400 页面照片，只有文字状线条、没有文本层 | 场景方法·文档结构（无文本层降级） | `VisionScenes.structureDocument` | `status=PARTIAL`，告警 `NO_TEXT_LAYER` |

### 1.3 文档与文本素材

| 文件 | 内容说明 | 对应能力 | 调用入口 | 预期结果（已实测） |
| --- | --- | --- | --- | --- |
| `pdf/report.pdf` | A4 单页 PDF，含 26 pt 标题、11 pt 正文、9 pt 页脚，带真实文本层 | 图片分析（PDF） | `VisionAnalyzer.analyzeImage` | `kind=pdf`，`pages=1`，`layout-region` 证据 4 条，`paramsUsed.pages=1` |
| `pdf/report.pdf` | 同上 | 文本分析（PDF 文本层） | `VisionAnalyzer.analyzeText` | `kind=pdf-text`，存在 `TITLE` 区域，`titleFontScale=1.8` |
| `pdf/report.pdf` | 同上 | 场景方法·文档结构 | `VisionScenes.structureDocument` | `status=OK`，`textLayer=true`，`regions=4`，`pages=1` |
| `text/notes.txt` | 标题 + 一个超长段落（60 句）+ 一个短段落 | 文本分析 | `VisionAnalyzer.analyzeText` | `kind=text`，`textParagraphs=6`，告警 `TEXT_FONT_SIZE_UNKNOWN`，存在 `layout` 工件 |
| `text/notes.txt` | 同上 | 场景方法·文本结构化 | `VisionScenes.structureText` | `status=OK`，`paragraphs=6`，`pages=1` |

### 1.4 媒体探测覆盖

| 输入 | 预期结果（已实测） |
| --- | --- |
| `videos/walk-a.mp4` | `VIDEO`、`mp4/mov`、`H264`、`200x150`、`fps=10.0`、`frames=40`、`decodable=true` |
| `images/objects.png` | `IMAGE`、`imageio`、`160x120`、`frames=1`、`decodable=true` |
| `pdf/report.pdf` | `PDF`、`pdf`、`794x1123`、`frames=1`、`decodable=true` |
| `videos/unsupported-hevc.mp4` | `VIDEO`、`hvc1`、`decodable=false` |

---

## 2. 重新生成与验证

在 `visionkit-demo` 目录下执行：

```bash
# 1. 编译 demo（依赖已安装的 visionkit 构件）
mvn -q -DskipTests compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt

# 2. 重新生成全部素材（覆盖 test-materials/）
java -cp "target/classes:$(cat target/cp.txt)" \
  com.wgh.visionkit.demo.TestMaterialsGenerator test-materials

# 3. 命令行逐项校验（任一断言失败则退出码非 0）
java -cp "target/classes:$(cat target/cp.txt)" \
  com.wgh.visionkit.demo.MaterialsVerifier test-materials

# 4. 通过 Demo 服务校验
java -cp "target/classes:$(cat target/cp.txt)" \
  com.wgh.visionkit.demo.DemoServer 18080
curl -s http://127.0.0.1:18080/api/materials | python3 -m json.tool
```

`/api/materials` 返回结构：

```json
{
  "ok": true,
  "root": ".../visionkit-demo/test-materials",
  "passed": 29,
  "failed": 0,
  "total": 29,
  "elapsedMillis": 0,
  "checks": [
    {"capability": "mediaProbe", "detail": "...", "passed": true, "message": ""}
  ]
}
```

---

## 3. 说明与边界

- 素材完全由代码合成，不含外部版权内容；重复生成结果稳定。
- 视频由 JCodec 编码为 H.264 MP4，与 `visionkit-media` 的纯 Java 解码路径一致；`unsupported-hevc.mp4` 用于验证“不支持格式显式失败而不是静默降级”。
- 事件层的 `REGION_OCCUPIED` 使用 `occupiedCoverage=0.02`：移动目标在 MOG2 中主要保留运动边缘，覆盖率低于静态目标的理论面积；该阈值已在素材上实测稳定触发。
- `reidentifyVideo` 对 `walk-a.mp4` 只得到 1 个轨迹/1 个分组，原因是视频解码后进入外观分析的是灰度帧，且画面中只有一个持续移动的目标；同源分组能力由 `objects.png` 的多目标分组场景覆盖。
- `structureDocument` 对页面照片返回 `PARTIAL` 属于设计行为：没有文本层时不会伪造文字或字段，只返回前景块并给出 `NO_TEXT_LAYER` 告警。
