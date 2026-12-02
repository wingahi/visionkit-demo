package com.wgh.visionkit.demo;

import com.wgh.visionkit.api.Point2D;
import com.wgh.visionkit.api.Rect;
import com.wgh.visionkit.events.CrossLine;
import com.wgh.visionkit.events.EventConfig;
import com.wgh.visionkit.events.EventType;
import com.wgh.visionkit.events.Zone;
import com.wgh.visionkit.layout.LayoutResult;
import com.wgh.visionkit.layout.RegionType;
import com.wgh.visionkit.media.MediaCapabilities;
import com.wgh.visionkit.media.MediaInfo;
import com.wgh.visionkit.media.MediaInputs;
import com.wgh.visionkit.media.MediaType;
import com.wgh.visionkit.task.AnalysisOptions;
import com.wgh.visionkit.task.AnalysisResult;
import com.wgh.visionkit.task.CompareResult;
import com.wgh.visionkit.task.ReIdResult;
import com.wgh.visionkit.task.SceneOptions;
import com.wgh.visionkit.task.SceneResult;
import com.wgh.visionkit.task.SceneStatus;
import com.wgh.visionkit.task.TemporalCompareResult;
import com.wgh.visionkit.task.VisionAnalyzer;
import com.wgh.visionkit.task.VisionScenes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runs every upper-level visionkit capability against the generated materials
 * and reports PASS/FAIL per expectation.
 *
 * <p>This is the executable form of {@code test-materials/MANIFEST.md}. Run with
 * {@code java ... MaterialsVerifier [materialsDir]}. The same report is exposed
 * by the demo server at {@code GET /api/materials}.</p>
 */
public final class MaterialsVerifier {
    private MaterialsVerifier() {
    }

    public static void main(String[] args) {
        Path root = Path.of(args.length > 0 ? args[0] : "test-materials");
        Report report = verify(root);
        print(report);
        if (report.failed() > 0) {
            System.exit(1);
        }
    }

    public static Report verify(Path root) {
        long start = System.nanoTime();
        List<Check> checks = new ArrayList<>();
        Path absolute = root.toAbsolutePath().normalize();
        Materials materials = Materials.under(absolute);
        List<Path> required = List.of(materials.videoA(), materials.videoB(),
                materials.unsupportedVideo(), materials.objects(), materials.compareA(),
                materials.compareB(), materials.surface(), materials.pageImage(),
                materials.pdf(), materials.text());
        List<Path> missing = required.stream().filter(p -> !Files.isRegularFile(p)).toList();
        if (!missing.isEmpty()) {
            for (Path path : missing) {
                checks.add(new Check("materials", path.toString(), false,
                        "missing input file"));
            }
            return new Report(absolute, checks, elapsed(start));
        }

        VisionAnalyzer analyzer = new VisionAnalyzer();
        VisionScenes scenes = new VisionScenes(analyzer);
        run(checks, "mediaProbe", () -> mediaProbe(checks, materials));
        run(checks, "analyzeVideo", () -> analyzeVideo(checks, analyzer, materials));
        run(checks, "analyzeImage", () -> analyzeImage(checks, analyzer, materials));
        run(checks, "analyzeText", () -> analyzeText(checks, analyzer, materials));
        run(checks, "eventLayer", () -> eventLayer(checks, analyzer, materials));
        run(checks, "sameSourceGrouping", () -> grouping(checks, analyzer, materials));
        run(checks, "compareInputs", () -> comparison(checks, analyzer, materials));
        run(checks, "sequenceAlignment", () -> alignment(checks, analyzer, materials));
        run(checks, "sceneMethods", () -> sceneMethods(checks, scenes, materials));
        return new Report(absolute, checks, elapsed(start));
    }

    // ------------------------------------------------------------ media probe

    private static void mediaProbe(List<Check> checks, Materials m) {
        MediaInfo video = MediaInputs.probe(m.videoA());
        check(checks, "mediaProbe", video.type() == MediaType.VIDEO && video.decodable()
                        && video.width() == 200 && video.height() == 150
                        && Math.abs(video.fps() - 10.0) < 0.01 && video.totalFrames() == 40,
                "video walk-a.mp4 -> " + describe(video));

        MediaInfo image = MediaInputs.probe(m.objects());
        check(checks, "mediaProbe", image.type() == MediaType.IMAGE && image.decodable()
                        && image.width() == 160 && image.height() == 120,
                "image objects.png -> " + describe(image));

        MediaInfo pdf = MediaInputs.probe(m.pdf());
        check(checks, "mediaProbe", pdf.type() == MediaType.PDF && pdf.decodable()
                        && pdf.totalFrames() == 1,
                "pdf report.pdf -> " + describe(pdf));

        MediaInfo unsupported = MediaInputs.probe(m.unsupportedVideo());
        check(checks, "mediaProbe", unsupported.type() == MediaType.VIDEO
                        && !unsupported.decodable(),
                "unsupported-hevc.mp4 -> " + describe(unsupported));

        check(checks, "mediaProbe",
                MediaCapabilities.isVerifiedContainer("mp4")
                        && MediaCapabilities.isSupportedSampleEntry("avc1")
                        && !MediaCapabilities.isSupportedSampleEntry("hvc1"),
                "capability matrix: mp4 verified, avc1 supported, hvc1 rejected");
    }

    // ---------------------------------------------------------- analyzeVideo

    private static void analyzeVideo(List<Check> checks, VisionAnalyzer analyzer, Materials m) {
        AnalysisResult result = analyzer.analyzeVideo(m.videoA(), videoOptions());
        check(checks, "analyzeVideo", result.kind().equals("video")
                        && result.diagnostics().framesProcessed() >= 30,
                "kind=" + result.kind() + ", framesProcessed="
                        + result.diagnostics().framesProcessed());
        check(checks, "analyzeVideo",
                result.artifacts().containsKey("changePoints")
                        && result.paramsUsed().containsKey("tileSize")
                        && result.paramsUsed().containsKey("varThreshold")
                        && result.paramsUsed().containsKey("maxAge")
                        && result.paramsUsed().containsKey("noiseSigma"),
                "changePoints=" + result.artifacts().containsKey("changePoints")
                        + ", params=" + picked(result.paramsUsed(),
                        "tileSize", "varThreshold", "maxAge", "noiseSigma"));
        check(checks, "analyzeVideo", !result.events().isEmpty(),
                "events=" + eventTypes(result.events()));
    }

    // ---------------------------------------------------------- analyzeImage

    private static void analyzeImage(List<Check> checks, VisionAnalyzer analyzer, Materials m) {
        AnalysisResult image = analyzer.analyzeImage(m.objects(), AnalysisOptions.defaults());
        check(checks, "analyzeImage", image.kind().equals("image")
                        && image.artifacts().containsKey("segmentation")
                        && image.artifacts().containsKey("rpca")
                        && !image.evidence().isEmpty()
                        && image.paramsUsed().containsKey("rpcaThreshold"),
                "kind=" + image.kind() + ", evidence=" + image.evidence().size()
                        + ", rpcaThreshold=" + image.paramsUsed().get("rpcaThreshold"));

        AnalysisResult pdf = analyzer.analyzeImage(m.pdf(), AnalysisOptions.defaults());
        LayoutResult layout = pdf.artifact("layout", LayoutResult.class);
        long layoutEvidence = pdf.evidence().stream()
                .filter(e -> e.kind().equals("layout-region")).count();
        check(checks, "analyzeImage", pdf.kind().equals("pdf") && layout != null
                        && layout.pages().size() == 1 && layoutEvidence > 0,
                "kind=" + pdf.kind() + ", pages="
                        + (layout == null ? -1 : layout.pages().size())
                        + ", layoutEvidence=" + layoutEvidence);
    }

    // ----------------------------------------------------------- analyzeText

    private static void analyzeText(List<Check> checks, VisionAnalyzer analyzer, Materials m) {
        AnalysisResult text = analyzer.analyzeText(m.text(), AnalysisOptions.defaults());
        List<?> paragraphs = (List<?>) text.artifacts()
                .getOrDefault("textParagraphs", List.of());
        boolean fontWarning = text.warnings().stream()
                .anyMatch(w -> w.code().equals("TEXT_FONT_SIZE_UNKNOWN"));
        check(checks, "analyzeText", text.kind().equals("text") && paragraphs.size() >= 3
                        && fontWarning && text.artifacts().containsKey("layout"),
                "kind=" + text.kind() + ", paragraphs=" + paragraphs.size()
                        + ", fontWarning=" + fontWarning);

        AnalysisResult pdf = analyzer.analyzeText(m.pdf(), AnalysisOptions.defaults());
        LayoutResult layout = pdf.artifact("layout", LayoutResult.class);
        boolean title = layout != null && layout.pages().stream()
                .flatMap(page -> page.regions().stream())
                .anyMatch(region -> region.type() == RegionType.TITLE);
        double titleScale = number(pdf.paramsUsed().get("titleFontScale"));
        check(checks, "analyzeText", pdf.kind().equals("pdf-text") && title
                        && titleScale > 1.3,
                "kind=" + pdf.kind() + ", titleRegion=" + title
                        + ", titleFontScale=" + titleScale);
    }

    // ------------------------------------------------------------ event layer

    private static void eventLayer(List<Check> checks, VisionAnalyzer analyzer, Materials m) {
        AnalysisResult result = analyzer.analyzeVideo(m.videoA(),
                AnalysisOptions.builder().maxFrames(40).eventConfig(eventConfig()).build());
        Set<EventType> types = EnumSet.noneOf(EventType.class);
        result.events().forEach(event -> types.add(event.type()));
        check(checks, "eventLayer", types.contains(EventType.INTRUSION)
                        && types.contains(EventType.LOITERING),
                "zone rules -> " + types);
        check(checks, "eventLayer", types.contains(EventType.ENTRY)
                        && types.contains(EventType.PEAK_COUNT),
                "counting rules -> " + types);
        check(checks, "eventLayer", types.contains(EventType.REGION_OCCUPIED),
                "occupancy rules -> " + types);
    }

    // -------------------------------------------------------- same-source group

    private static void grouping(List<Check> checks, VisionAnalyzer analyzer, Materials m) {
        ReIdResult image = analyzer.reidentifyImage(m.objects(), AnalysisOptions.defaults());
        long multi = image.groups().stream()
                .filter(group -> group.objectIds().size() >= 2).count();
        check(checks, "sameSourceGrouping", image.kind().equals("image-reid")
                        && image.objects().size() >= 3 && multi >= 1,
                "image -> objects=" + image.objects().size() + ", groups="
                        + image.groups().size() + ", multiObjectGroups=" + multi);

        ReIdResult video = analyzer.reidentifyVideo(m.videoA(), videoOptions());
        check(checks, "sameSourceGrouping", video.kind().equals("video-reid")
                        && !video.objects().isEmpty() && !video.groups().isEmpty(),
                "video -> objects=" + video.objects().size() + ", groups="
                        + video.groups().size());
    }

    // ------------------------------------------------------- two-input compare

    private static void comparison(List<Check> checks, VisionAnalyzer analyzer, Materials m) {
        CompareResult images = analyzer.compareImages(m.compareA(), m.compareB(),
                AnalysisOptions.defaults());
        check(checks, "compareInputs", images.mode().equals("image-image")
                        && !images.matched().isEmpty()
                        && !images.movedOrDeformed().isEmpty()
                        && !images.onlyB().isEmpty(),
                "image -> matched=" + images.matched().size() + ", movedOrDeformed="
                        + images.movedOrDeformed().size() + ", onlyA=" + images.onlyA().size()
                        + ", onlyB=" + images.onlyB().size());

        CompareResult videos = analyzer.compareVideos(m.videoA(), m.videoB(), videoOptions());
        int pairs = videos.matched().size() + videos.movedOrDeformed().size();
        check(checks, "compareInputs", videos.mode().equals("video-video") && pairs > 0
                        && videos.eventDelta() != null,
                "video -> matched=" + videos.matched().size() + ", movedOrDeformed="
                        + videos.movedOrDeformed().size() + ", onlyB=" + videos.onlyB().size()
                        + ", eventDelta=" + videos.eventDelta());
    }

    // ------------------------------------------------------- sequence align

    private static void alignment(List<Check> checks, VisionAnalyzer analyzer, Materials m) {
        TemporalCompareResult aligned = analyzer.compareVideosAligned(m.videoA(), m.videoB(),
                videoOptions());
        long added = aligned.changes().stream()
                .filter(change -> change.kind().equals("ADDED")).count();
        long removed = aligned.changes().stream()
                .filter(change -> change.kind().equals("REMOVED")).count();
        check(checks, "sequenceAlignment", aligned.mode().equals("video-video-aligned")
                        && aligned.ticks() == 40 && !aligned.changes().isEmpty() && added > 0,
                "ticks=" + aligned.ticks() + ", changes=" + aligned.changes().size()
                        + " (ADDED=" + added + ", REMOVED=" + removed + ")");
    }

    // ---------------------------------------------------------- scene methods

    private static void sceneMethods(List<Check> checks, VisionScenes scenes, Materials m) {
        SceneOptions options = sceneOptions();

        SceneResult fixed = scenes.fixedCameraMonitoring(m.videoA(), options);
        check(checks, "sceneMethods", fixed.status() == SceneStatus.OK
                        && conclusion(fixed, "eventCount") > 0
                        && fixed.conclusions().get("peakTracks") != null,
                "fixedCameraMonitoring -> status=" + fixed.status() + ", eventCount="
                        + conclusion(fixed, "eventCount") + ", peakTracks="
                        + fixed.conclusions().get("peakTracks"));

        SceneResult zone = scenes.zoneSafety(m.videoA(), options);
        Set<EventType> zoneTypes = EnumSet.noneOf(EventType.class);
        zone.events().forEach(event -> zoneTypes.add(event.type()));
        check(checks, "sceneMethods", zone.status() == SceneStatus.OK
                        && (zoneTypes.contains(EventType.INTRUSION)
                        || zoneTypes.contains(EventType.LOITERING))
                        && Boolean.TRUE.equals(zone.conclusions()
                        .get("intrusionZonesConfigured")),
                "zoneSafety -> status=" + zone.status() + ", events=" + zoneTypes);

        SceneResult footfall = scenes.footfallAndOccupancy(m.videoA(), options);
        @SuppressWarnings("unchecked")
        Map<String, Object> lineCounts = (Map<String, Object>) footfall.conclusions()
                .get("lineCounts");
        check(checks, "sceneMethods", footfall.status() == SceneStatus.OK
                        && lineCounts != null && lineCounts.containsKey("gate-line")
                        && footfall.conclusions().get("peakCount") != null,
                "footfallAndOccupancy -> status=" + footfall.status() + ", lineCounts="
                        + lineCounts + ", peakCount=" + footfall.conclusions().get("peakCount"));

        SceneResult health = scenes.cameraHealth(m.videoA(), options);
        check(checks, "sceneMethods", health.status() == SceneStatus.OK
                        && health.conclusions().get("cameraFaults") instanceof Number
                        && health.conclusions().get("healthy") instanceof Boolean,
                "cameraHealth -> status=" + health.status() + ", healthy="
                        + health.conclusions().get("healthy") + ", faults="
                        + health.conclusions().get("cameraFaults"));

        SceneResult surface = scenes.inspectSurface(m.surface(), SceneOptions.defaults());
        SceneResult surfaceVideo = scenes.inspectSurface(m.videoA(), SceneOptions.defaults());
        check(checks, "sceneMethods", surface.status() == SceneStatus.OK
                        && "DEFECT_CANDIDATE".equals(surface.conclusions().get("verdict"))
                        && conclusion(surface, "defectCount") > 0
                        && surfaceVideo.status() == SceneStatus.UNSUPPORTED,
                "inspectSurface -> status=" + surface.status() + ", verdict="
                        + surface.conclusions().get("verdict") + ", defects="
                        + conclusion(surface, "defectCount") + ", videoStatus="
                        + surfaceVideo.status());

        SceneResult document = scenes.structureDocument(m.pdf(), SceneOptions.defaults());
        SceneResult photo = scenes.structureDocument(m.pageImage(), SceneOptions.defaults());
        boolean noTextLayer = photo.warnings().stream()
                .anyMatch(w -> w.code().equals("NO_TEXT_LAYER"));
        check(checks, "sceneMethods", document.status() == SceneStatus.OK
                        && Boolean.TRUE.equals(document.conclusions().get("textLayer"))
                        && conclusion(document, "regions") > 0
                        && photo.status() == SceneStatus.PARTIAL && noTextLayer,
                "structureDocument -> pdf status=" + document.status() + ", regions="
                        + conclusion(document, "regions") + "; photo status=" + photo.status());

        SceneResult textFile = scenes.structureText(m.text(), SceneOptions.defaults());
        SceneResult textString = scenes.structureText(read(m.text()), SceneOptions.defaults());
        check(checks, "sceneMethods", textFile.status() == SceneStatus.OK
                        && conclusion(textString, "paragraphs") >= 3,
                "structureText -> fileStatus=" + textFile.status() + ", paragraphs="
                        + conclusion(textString, "paragraphs") + ", pages="
                        + conclusion(textString, "pages"));

        SceneResult grouping = scenes.groupSimilarObjects(m.objects(), SceneOptions.defaults());
        check(checks, "sceneMethods", grouping.status() == SceneStatus.OK
                        && conclusion(grouping, "multiObjectGroups") >= 1,
                "groupSimilarObjects -> status=" + grouping.status() + ", objects="
                        + conclusion(grouping, "objectCount") + ", multiObjectGroups="
                        + conclusion(grouping, "multiObjectGroups"));

        SceneResult compared = scenes.compareInputs(m.compareA(), m.compareB(),
                SceneOptions.defaults());
        SceneResult mixed = scenes.compareInputs(m.objects(), m.videoA(),
                SceneOptions.defaults());
        check(checks, "sceneMethods", compared.status() == SceneStatus.OK
                        && conclusion(compared, "matched") > 0
                        && conclusion(compared, "onlyB") > 0
                        && mixed.status() == SceneStatus.UNSUPPORTED,
                "compareInputs -> status=" + compared.status() + ", matched="
                        + conclusion(compared, "matched") + ", onlyB="
                        + conclusion(compared, "onlyB") + ", mixedStatus=" + mixed.status());
    }

    // ---------------------------------------------------------------- helpers

    private static AnalysisOptions videoOptions() {
        return AnalysisOptions.builder().maxFrames(40).build();
    }

    private static EventConfig eventConfig() {
        return EventConfig.builder()
                .zones(List.of(gate()))
                .occupancyRegions(List.of(gate()))
                .lines(List.of(gateLine()))
                .dwell(8, 8)
                .occupancy(0.02, 0.005, 3)
                .merging(2, 0)
                .build();
    }

    private static SceneOptions sceneOptions() {
        return SceneOptions.builder()
                .zones(List.of(gate()))
                .occupancyRegions(List.of(gate()))
                .lines(List.of(gateLine()))
                .analysis(AnalysisOptions.builder().maxFrames(40)
                        .eventConfig(eventConfig()).build())
                .build();
    }

    private static Zone gate() {
        return new Zone("gate", new Rect(10, 40, 80, 110));
    }

    /** Moving left-to-right crosses into the negative side; that is an ENTRY. */
    private static CrossLine gateLine() {
        return new CrossLine("gate-line", new Point2D(100, 0),
                new Point2D(100, 150), false);
    }

    private static int conclusion(SceneResult result, String key) {
        Object value = result.conclusions().get(key);
        return value instanceof Number number ? number.intValue() : -1;
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : Double.NaN;
    }

    private static String describe(MediaInfo info) {
        return info.type() + " template=" + info.container() + "/" + info.videoCodec()
                + " " + info.width() + "x" + info.height() + " fps=" + info.fps()
                + " frames=" + info.totalFrames() + " decodable=" + info.decodable()
                + (info.decodable() ? "" : " detail=" + info.detail());
    }

    private static String eventTypes(List<com.wgh.visionkit.events.Event> events) {
        return events.stream().map(event -> event.type().name()).distinct()
                .collect(Collectors.joining(","));
    }

    private static String picked(Map<String, Object> values, String... keys) {
        Map<String, Object> picked = new LinkedHashMap<>();
        for (String key : keys) {
            picked.put(key, values.get(key));
        }
        return picked.toString();
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (Exception e) {
            return "";
        }
    }

    private static long elapsed(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    private static void check(List<Check> checks, String capability, boolean passed,
                              String detail) {
        checks.add(new Check(capability, detail, passed, passed ? "" : "unexpected result"));
    }

    private static void run(List<Check> checks, String capability, Runnable body) {
        try {
            body.run();
        } catch (Throwable error) {
            checks.add(new Check(capability, "threw " + error.getClass().getSimpleName(),
                    false, String.valueOf(error.getMessage())));
        }
    }

    private static void print(Report report) {
        System.out.println("materials: " + report.root());
        for (Check check : report.checks()) {
            System.out.printf("[%s] %-18s %s%n", check.passed() ? "PASS" : "FAIL",
                    check.capability(), check.detail());
            if (!check.passed()) {
                System.out.println("       " + check.message());
            }
        }
        System.out.printf("%n%d passed, %d failed, %d checks in %d ms%n",
                report.passed(), report.failed(), report.checks().size(),
                report.elapsedMillis());
    }

    public static Map<String, Object> asJson(Report report) {
        List<Object> checks = new ArrayList<>();
        for (Check check : report.checks()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("capability", check.capability());
            item.put("detail", check.detail());
            item.put("passed", check.passed());
            item.put("message", check.message());
            checks.add(item);
        }
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("ok", report.failed() == 0);
        json.put("root", report.root().toString());
        json.put("passed", report.passed());
        json.put("failed", report.failed());
        json.put("total", report.checks().size());
        json.put("elapsedMillis", report.elapsedMillis());
        json.put("checks", checks);
        return json;
    }

    // ---------------------------------------------------------------- records

    public record Check(String capability, String detail, boolean passed, String message) {
    }

    public record Report(Path root, List<Check> checks, long elapsedMillis) {
        public Report {
            checks = List.copyOf(checks);
        }

        public long passed() {
            return checks.stream().filter(Check::passed).count();
        }

        public long failed() {
            return checks.stream().filter(check -> !check.passed()).count();
        }
    }

    private record Materials(Path videoA, Path videoB, Path unsupportedVideo, Path objects,
                             Path compareA, Path compareB, Path surface, Path pageImage,
                             Path pdf, Path text) {
        static Materials under(Path root) {
            return new Materials(
                    root.resolve("videos/walk-a.mp4"),
                    root.resolve("videos/walk-b.mp4"),
                    root.resolve("videos/unsupported-hevc.mp4"),
                    root.resolve("images/objects.png"),
                    root.resolve("images/compare-a.png"),
                    root.resolve("images/compare-b.png"),
                    root.resolve("images/surface-defect.png"),
                    root.resolve("images/page-without-text.png"),
                    root.resolve("pdf/report.pdf"),
                    root.resolve("text/notes.txt"));
        }
    }
}
