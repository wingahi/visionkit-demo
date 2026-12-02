package com.wgh.visionkit.demo;

import com.sun.net.httpserver.HttpExchange;
import com.wgh.visionkit.anomaly.RpcaResult;
import com.wgh.visionkit.api.ErrorCode;
import com.wgh.visionkit.api.ImageFrame;
import com.wgh.visionkit.api.Mask;
import com.wgh.visionkit.api.PixelFormat;
import com.wgh.visionkit.api.Point2D;
import com.wgh.visionkit.api.Rect;
import com.wgh.visionkit.api.VisionException;
import com.wgh.visionkit.events.CrossLine;
import com.wgh.visionkit.events.Event;
import com.wgh.visionkit.events.Evidence;
import com.wgh.visionkit.events.Zone;
import com.wgh.visionkit.layout.LayoutResult;
import com.wgh.visionkit.layout.PageLayout;
import com.wgh.visionkit.layout.Region;
import com.wgh.visionkit.layout.Table;
import com.wgh.visionkit.layout.TableCell;
import com.wgh.visionkit.media.MediaInfo;
import com.wgh.visionkit.media.MediaInputs;
import com.wgh.visionkit.media.MediaType;
import com.wgh.visionkit.media.VideoFrameSequence;
import com.wgh.visionkit.media.VideoSourceConfig;
import com.wgh.visionkit.segmentation.Blob;
import com.wgh.visionkit.segmentation.SegmentationResult;
import com.wgh.visionkit.task.AnalysisDiagnostics;
import com.wgh.visionkit.task.AnalysisOptions;
import com.wgh.visionkit.task.AnalysisResult;
import com.wgh.visionkit.task.AnalysisWarning;
import com.wgh.visionkit.task.CancellationToken;
import com.wgh.visionkit.task.CompareResult;
import com.wgh.visionkit.task.ObjectSummary;
import com.wgh.visionkit.task.ReIdResult;
import com.wgh.visionkit.task.SceneOptions;
import com.wgh.visionkit.task.SceneResult;
import com.wgh.visionkit.task.TaskEvidence;
import com.wgh.visionkit.task.TemporalCompareResult;
import com.wgh.visionkit.task.VisionAnalyzer;
import com.wgh.visionkit.task.VisionScenes;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HTTP surface for the media, task, event and scene layers. Uploads are
 * multipart; every response carries paramsUsed, warnings, diagnostics and the
 * visual artefacts (masks, boxes, tables) the page draws. A job id lets the page
 * cancel a long decode and later request an evidence frame by number.
 */
final class LayersApi {
    private static final long MAX_UPLOAD = 256L * 1024 * 1024;
    private static final long JOB_TTL_MILLIS = 60L * 60 * 1000;

    private final VisionAnalyzer analyzer = new VisionAnalyzer();
    private final VisionScenes scenes = new VisionScenes();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    private record Job(String id, Path first, Path second, CancellationToken token,
                       long createdAt) {
    }

    private record Part(String name, String filename, byte[] data) {
    }

    void handle(HttpExchange exchange) throws IOException {
        cleanup();
        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/cancel")) {
            String jobId = query(exchange).getOrDefault("job", "");
            Job job = jobs.get(jobId);
            if (job != null) {
                job.token.cancel();
            }
            DemoServer.respond(exchange, 200, DemoServer.ok(Map.of("cancelled", job != null)));
            return;
        }
        if (path.endsWith("/frame")) {
            frame(exchange);
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            DemoServer.respond(exchange, 405,
                    DemoServer.error("INVALID_INPUT", "POST required", Map.of(), false));
            return;
        }
        String jobId = exchange.getRequestHeaders().getFirst("X-Job-Id");
        if (jobId == null || jobId.isBlank()) {
            jobId = UUID.randomUUID().toString();
        }
        try {
            List<Part> parts = readParts(exchange);
            Map<String, String> fields = new LinkedHashMap<>();
            Map<String, Path> files = new LinkedHashMap<>();
            Path jobRoot = Files.createTempDirectory("visionkit-demo-" + jobId.substring(0, 8));
            for (Part part : parts) {
                if (part.filename != null && !part.filename.isBlank()) {
                    Path target = jobRoot.resolve(safeName(part.filename));
                    Files.write(target, part.data);
                    files.put(part.name, target);
                } else {
                    fields.put(part.name, new String(part.data, StandardCharsets.UTF_8));
                }
            }
            String kind = fields.getOrDefault("kind", path.endsWith("/scene")
                    ? "scene" : "video");
            Map<String, Object> options = parseOptions(fields.get("options"));
            CancellationToken token = new CancellationToken();
            Job job = new Job(jobId, files.get("file"), files.get("fileB"), token,
                    System.currentTimeMillis());
            jobs.put(jobId, job);

            Object result = switch (kind) {
                case "probe" -> probe(requireFile(job.first));
                case "image" -> task(analyzer.analyzeImage(requireFile(job.first),
                        analysisOptions(options, token)));
                case "video", "events" -> task(analyzer.analyzeVideo(requireFile(job.first),
                        analysisOptions(options, token)));
                case "text" -> text(fields, files, options, token);
                case "reid" -> reid(job, options, token);
                case "compare" -> compare(job, options, token);
                case "aligned" -> aligned(job, options, token);
                case "scene" -> scene(fields, job, options, token);
                default -> throw new IllegalArgumentException("unknown kind: " + kind);
            };
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("jobId", jobId);
            response.put("kind", kind);
            response.putAll(objectMap(result));
            DemoServer.respond(exchange, 200, DemoServer.ok(response));
        } catch (VisionException e) {
            DemoServer.respond(exchange, 400,
                    DemoServer.error(e.code().name(), e.getMessage(), e.context(), e.retryable()));
        } catch (IllegalArgumentException e) {
            DemoServer.respond(exchange, 400,
                    DemoServer.error(ErrorCode.INVALID_INPUT.name(), e.getMessage(), Map.of(),
                            false));
        } catch (Throwable e) {
            e.printStackTrace();
            DemoServer.respond(exchange, 500,
                    DemoServer.error(ErrorCode.INTERNAL.name(),
                            e.getClass().getSimpleName() + ": " + e.getMessage(), Map.of(),
                            false));
        }
    }

    // ------------------------------------------------------------- layer calls

    private Map<String, Object> probe(Path file) {
        MediaInfo info = MediaInputs.probe(file);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", "media");
        Map<String, Object> media = new LinkedHashMap<>();
        media.put("type", info.type().name());
        media.put("container", info.container());
        media.put("codec", info.videoCodec());
        media.put("width", info.width());
        media.put("height", info.height());
        media.put("fps", info.fps());
        media.put("totalFrames", info.totalFrames());
        media.put("durationMillis", info.durationMillis());
        media.put("decodable", info.decodable());
        media.put("detail", info.detail());
        out.put("media", media);
        return out;
    }

    private Map<String, Object> text(Map<String, String> fields, Map<String, Path> files,
                                     Map<String, Object> options, CancellationToken token) {
        if (files.containsKey("file")) {
            return task(analyzer.analyzeText(files.get("file"),
                    analysisOptions(options, token)));
        }
        String value = fields.getOrDefault("text", "");
        if (value.isBlank()) {
            throw new IllegalArgumentException("text or PDF file is required");
        }
        return task(analyzer.analyzeText(value, analysisOptions(options, token)));
    }

    private Map<String, Object> reid(Job job, Map<String, Object> options,
                                     CancellationToken token) {
        Path file = requireFile(job.first);
        MediaType type = MediaInputs.detectType(file);
        AnalysisOptions analysis = analysisOptions(options, token);
        ReIdResult result = type == MediaType.VIDEO
                ? analyzer.reidentifyVideo(file, analysis)
                : analyzer.reidentifyImage(file, analysis);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", "task-reid");
        out.put("kind", result.kind());
        List<Object> groups = new ArrayList<>();
        for (ReIdResult.Group group : result.groups()) {
            groups.add(Map.of("groupId", group.groupId(), "objectIds", group.objectIds(),
                    "meanSimilarity", group.meanSimilarity(),
                    "minSimilarity", group.minSimilarity(), "pairCount", group.pairCount()));
        }
        out.put("groups", groups);
        out.put("objects", objects(result.objects()));
        out.put("caveat", ReIdResult.CAVEAT);
        out.put("paramsUsed", result.paramsUsed());
        out.put("warnings", warnings(result.warnings()));
        out.put("diagnostics", diagnostics(result.diagnostics()));
        return out;
    }

    private Map<String, Object> compare(Job job, Map<String, Object> options,
                                        CancellationToken token) {
        Path a = requireFile(job.first);
        Path b = requireFile(job.second);
        MediaType typeA = MediaInputs.detectType(a);
        MediaType typeB = MediaInputs.detectType(b);
        AnalysisOptions analysis = analysisOptions(options, token);
        CompareResult result;
        if (typeA == MediaType.IMAGE && typeB == MediaType.IMAGE) {
            result = analyzer.compareImages(a, b, analysis);
        } else if (typeA == MediaType.VIDEO && typeB == MediaType.VIDEO) {
            result = analyzer.compareVideos(a, b, analysis);
        } else {
            throw new IllegalArgumentException("comparison needs image+image or video+video");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", "task-compare");
        out.put("mode", result.mode());
        out.put("pairs", pairs(result.matched(), "matched"));
        out.put("movedOrDeformed", pairs(result.movedOrDeformed(), "movedOrDeformed"));
        out.put("onlyA", objects(result.onlyA()));
        out.put("onlyB", objects(result.onlyB()));
        out.put("eventDelta", result.eventDelta());
        out.put("changeRegions", regions(result.changeRegions()));
        out.put("caveat", CompareResult.CAVEAT);
        out.put("paramsUsed", result.paramsUsed());
        out.put("warnings", warnings(result.warnings()));
        out.put("diagnostics", diagnostics(result.diagnostics()));
        return out;
    }

    private Map<String, Object> aligned(Job job, Map<String, Object> options,
                                        CancellationToken token) {
        TemporalCompareResult result = analyzer.compareVideosAligned(requireFile(job.first),
                requireFile(job.second), analysisOptions(options, token));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", "task-aligned");
        out.put("mode", result.mode());
        out.put("ticks", result.ticks());
        List<Object> changes = new ArrayList<>();
        for (TemporalCompareResult.RegionChange change : result.changes()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", change.kind());
            item.put("cellX", change.cellX());
            item.put("cellY", change.cellY());
            item.put("region", region(change.region()));
            item.put("startTick", change.startTick());
            item.put("endTick", change.endTick());
            item.put("startNanos", change.startNanos());
            item.put("endNanos", change.endNanos());
            item.put("countA", change.countA());
            item.put("countB", change.countB());
            item.put("coverageA", change.coverageA());
            item.put("coverageB", change.coverageB());
            changes.add(item);
        }
        out.put("changes", changes);
        out.put("counts", result.counts());
        out.put("caveat", result.caveat());
        out.put("paramsUsed", result.paramsUsed());
        out.put("warnings", warnings(result.warnings()));
        out.put("diagnostics", diagnostics(result.diagnostics()));
        return out;
    }

    private Map<String, Object> scene(Map<String, String> fields, Job job,
                                      Map<String, Object> options, CancellationToken token) {
        String name = fields.getOrDefault("scene", "");
        SceneOptions sceneOptions = sceneOptions(options, analysisOptions(options, token));
        Path file = job.first;
        SceneResult result;
        if ("structureText".equals(name)) {
            if (file != null) {
                result = scenes.structureText(file, sceneOptions);
            } else {
                result = scenes.structureText(fields.getOrDefault("text", ""), sceneOptions);
            }
        } else {
            Path input = requireFile(file);
            result = switch (name) {
                case "fixedCameraMonitoring" -> scenes.fixedCameraMonitoring(input, sceneOptions);
                case "zoneSafety" -> scenes.zoneSafety(input, sceneOptions);
                case "footfallAndOccupancy" ->
                        scenes.footfallAndOccupancy(input, sceneOptions);
                case "cameraHealth" -> scenes.cameraHealth(input, sceneOptions);
                case "inspectSurface" -> scenes.inspectSurface(input, sceneOptions);
                case "structureDocument" -> scenes.structureDocument(input, sceneOptions);
                case "groupSimilarObjects" -> scenes.groupSimilarObjects(input, sceneOptions);
                case "compareInputs" -> scenes.compareInputs(input, requireFile(job.second),
                        sceneOptions);
                default -> throw new IllegalArgumentException("unknown scene: " + name);
            };
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", "scene");
        out.put("scene", result.scene());
        out.put("status", result.status().name());
        out.put("conclusions", result.conclusions());
        out.put("events", events(result.events()));
        out.put("evidence", evidence(result.evidence()));
        out.put("paramsUsed", result.paramsUsed());
        out.put("warnings", warnings(result.warnings()));
        out.put("diagnostics", diagnostics(result.diagnostics()));
        out.put("capabilities", result.capabilities());
        out.put("upstreamRequirements", result.upstreamRequirements());
        out.put("limitations", result.limitations());
        return out;
    }

    private Map<String, Object> task(AnalysisResult result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", "task");
        out.put("mode", result.kind());
        out.put("events", events(result.events()));
        out.put("evidence", evidence(result.evidence()));
        out.put("paramsUsed", result.paramsUsed());
        out.put("warnings", warnings(result.warnings()));
        out.put("diagnostics", diagnostics(result.diagnostics()));
        out.put("artifacts", artifacts(result.artifacts()));
        return out;
    }

    // -------------------------------------------------------------- frame seek

    private void frame(HttpExchange exchange) throws IOException {
        Map<String, String> query = query(exchange);
        String jobId = query.getOrDefault("job", "");
        Job job = jobs.get(jobId);
        if (job == null || job.first == null) {
            DemoServer.respond(exchange, 404,
                    DemoServer.error("NOT_FOUND", "job has no retained input", Map.of(), false));
            return;
        }
        int frameIndex = parseInt(query.getOrDefault("frame", "0"), 0);
        String stream = query.getOrDefault("stream", "a");
        Path file = "b".equals(stream) && job.second != null ? job.second : job.first;
        BufferedImage image;
        MediaType type = MediaInputs.detectType(file);
        if (type == MediaType.IMAGE) {
            image = toImage(MediaInputs.readImage(file));
        } else if (type == MediaType.VIDEO) {
            VideoSourceConfig config = new VideoSourceConfig(frameIndex + 1, 1, () -> false);
            try (VideoFrameSequence sequence = MediaInputs.openVideo(file, config)) {
                ImageFrame frame = null;
                for (int i = 0; i <= frameIndex && sequence.next(); i++) {
                    frame = sequence.current();
                }
                if (frame == null) {
                    DemoServer.respond(exchange, 404,
                            DemoServer.error("NO_FRAMES", "frame not found", Map.of(), false));
                    return;
                }
                image = toImage(frame);
            }
        } else {
            DemoServer.respond(exchange, 400,
                    DemoServer.error("UNSUPPORTED_FORMAT", "frame preview needs image/video",
                            Map.of(), false));
            return;
        }
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(image, "png", png);
        DemoServer.respond(exchange, 200, DemoServer.ok(Map.of(
                "image", "data:image/png;base64," + Base64.getEncoder().encodeToString(
                        png.toByteArray()),
                "width", image.getWidth(), "height", image.getHeight(),
                "frame", frameIndex)));
    }

    private static BufferedImage toImage(ImageFrame frame) {
        BufferedImage image = new BufferedImage(frame.width(), frame.height(),
                BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < frame.height(); y++) {
            for (int x = 0; x < frame.width(); x++) {
                image.setRGB(x, y, frame.rgbAt(x, y));
            }
        }
        return image;
    }

    // ------------------------------------------------------------- serialization

    private static Map<String, Object> objectMap(Object value) {
        @SuppressWarnings("unchecked")
        Map<String, Object> map = value instanceof Map<?, ?> raw
                ? (Map<String, Object>) raw : Map.of();
        return map;
    }

    private static List<Object> events(List<Event> events) {
        List<Object> out = new ArrayList<>();
        for (Event event : events) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("eventId", event.eventId());
            item.put("type", event.type().name());
            item.put("startFrame", event.startFrame());
            item.put("endFrame", event.endFrame());
            item.put("startTimeNanos", event.startTimeNanos());
            item.put("endTimeNanos", event.endTimeNanos());
            item.put("trackIds", event.trackIds());
            item.put("severity", event.severity().name());
            item.put("confidence", event.confidence());
            item.put("ruleIds", event.ruleIds());
            item.put("notes", event.notes());
            item.put("criteria", event.type().criteria());
            item.put("unreliableWhen", event.type().unreliableWhen());
            Evidence evidence = event.evidence();
            if (evidence != null) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("frameId", evidence.frameId());
                detail.put("region", evidence.region() == null ? null : region(evidence.region()));
                detail.put("attributes", stringValues(evidence.attributes()));
                item.put("evidence", detail);
            }
            out.add(item);
        }
        return out;
    }

    private static List<Object> evidence(List<TaskEvidence> evidence) {
        List<Object> out = new ArrayList<>();
        for (TaskEvidence item : evidence) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("frameId", item.frameId());
            entry.put("kind", item.kind());
            entry.put("region", item.region() == null ? null : region(item.region()));
            entry.put("attributes", stringValues(item.attributes()));
            if (item.mask() != null) {
                entry.put("mask", mask(item.mask()));
            }
            out.add(entry);
        }
        return out;
    }

    private static Map<String, Object> artifacts(Map<String, Object> artifacts) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (artifacts == null) {
            return out;
        }
        for (Map.Entry<String, Object> entry : artifacts.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof SegmentationResult segmentation) {
                out.put(entry.getKey(), segmentation(segmentation));
            } else if (value instanceof LayoutResult layout) {
                out.put(entry.getKey(), layout(layout));
            } else if (value instanceof RpcaResult rpca) {
                out.put(entry.getKey(), rpca(rpca));
            } else if (value instanceof Mask mask) {
                out.put(entry.getKey(), mask(mask));
            } else if (value instanceof List<?> list) {
                out.put(entry.getKey(), Map.of("count", list.size()));
            } else if (value instanceof Number || value instanceof String
                    || value instanceof Boolean) {
                out.put(entry.getKey(), value);
            } else {
                out.put(entry.getKey(), String.valueOf(value));
            }
        }
        return out;
    }

    private static Map<String, Object> layout(LayoutResult layout) {
        List<Object> pages = new ArrayList<>();
        for (PageLayout page : layout.pages()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("page", page.pageNo());
            List<Object> regions = new ArrayList<>();
            for (Region region : page.regions()) {
                regions.add(Map.of("type", region.type().name(), "bbox", region.bbox().toString(),
                        "rect", region(region.bbox())));
            }
            entry.put("regions", regions);
            List<Object> tables = new ArrayList<>();
            for (Table table : page.tables()) {
                List<Object> cells = new ArrayList<>();
                for (TableCell cell : table.cells()) {
                    cells.add(Map.of("row", cell.row(), "col", cell.col(),
                            "rowSpan", cell.rowSpan(), "colSpan", cell.colSpan(),
                            "text", cell.text(), "rect", region(cell.bbox())));
                }
                tables.add(Map.of("rows", table.rows(), "cols", table.cols(),
                        "rect", region(table.bbox()), "cells", cells));
            }
            entry.put("tables", tables);
            entry.put("readingOrder", page.readingOrder());
            pages.add(entry);
        }
        return Map.of("pages", pages);
    }

    private static Map<String, Object> segmentation(SegmentationResult segmentation) {
        List<Object> blobs = new ArrayList<>();
        for (Blob blob : segmentation.blobs()) {
            blobs.add(Map.of("rect", region(blob.bbox()), "area", blob.area(),
                    "cx", blob.centroid().x(), "cy", blob.centroid().y()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("blobs", blobs);
        out.put("mask", mask(segmentation.foreground()));
        return out;
    }

    private static Map<String, Object> rpca(RpcaResult rpca) {
        List<Object> blobs = new ArrayList<>();
        for (Blob blob : rpca.blobs()) {
            blobs.add(Map.of("rect", region(blob.bbox()), "area", blob.area()));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("defectScore", rpca.imageScore());
        out.put("sparseEnergy", rpca.sparseEnergy());
        out.put("blobs", blobs);
        out.put("mask", mask(rpca.defectMask()));
        return out;
    }

    private static Map<String, Object> mask(Mask mask) {
        int width = mask.width();
        int height = mask.height();
        long pixels = (long) width * height;
        if (pixels > 1_500_000) {
            return Map.of("width", width, "height", height, "skipped", true,
                    "reason", "mask larger than 1.5M pixels");
        }
        byte[] bytes = new byte[(int) pixels];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (mask.get(x, y)) {
                    bytes[y * width + x] = (byte) 255;
                }
            }
        }
        return Map.of("width", width, "height", height, "skipped", false,
                "data", Base64.getEncoder().encodeToString(bytes));
    }

    private static List<Object> objects(List<ObjectSummary> summaries) {
        List<Object> out = new ArrayList<>();
        for (ObjectSummary object : summaries) {
            out.add(Map.of("objectId", object.objectId(), "source", object.source(),
                    "frameId", object.frameId(), "rect", region(object.bbox()),
                    "areaRatio", object.areaRatio(), "aspect", object.aspect()));
        }
        return out;
    }

    private static List<Object> pairs(List<CompareResult.Pair> pairs, String state) {
        List<Object> out = new ArrayList<>();
        for (CompareResult.Pair pair : pairs) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("state", state);
            item.put("idA", pair.idA());
            item.put("idB", pair.idB());
            item.put("similarity", pair.similarity());
            item.put("colorSimilarity", pair.colorSimilarity());
            item.put("textureSimilarity", pair.textureSimilarity());
            item.put("shapeSimilarity", pair.shapeSimilarity());
            item.put("centerShiftPx", pair.centerShiftPx());
            item.put("areaChangeRatio", pair.areaChangeRatio());
            item.put("rectA", region(pair.regionA()));
            item.put("rectB", region(pair.regionB()));
            out.add(item);
        }
        return out;
    }

    private static List<Object> regions(List<Rect> rects) {
        List<Object> out = new ArrayList<>();
        for (Rect rect : rects) {
            out.add(region(rect));
        }
        return out;
    }

    private static Map<String, Object> region(Rect rect) {
        return Map.of("x1", rect.x1(), "y1", rect.y1(), "x2", rect.x2(), "y2", rect.y2());
    }

    private static List<Object> warnings(List<AnalysisWarning> warnings) {
        List<Object> out = new ArrayList<>();
        for (AnalysisWarning warning : warnings) {
            out.add(Map.of("code", warning.code(), "message", warning.message()));
        }
        return out;
    }

    private static Map<String, Object> diagnostics(AnalysisDiagnostics diagnostics) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("framesDecoded", diagnostics.framesDecoded());
        out.put("framesProcessed", diagnostics.framesProcessed());
        out.put("elapsedMillis", diagnostics.elapsedMillis());
        out.put("peakHeapDeltaBytes", diagnostics.peakHeapDeltaBytes());
        out.put("backend", diagnostics.backend());
        out.put("cancelled", diagnostics.cancelled());
        out.put("details", diagnostics.details());
        return out;
    }

    private static Map<String, Object> stringValues(Map<String, Object> values) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (values == null) {
            return out;
        }
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            Object value = entry.getValue();
            out.put(entry.getKey(), value instanceof Number || value instanceof Boolean
                    || value instanceof String ? value : String.valueOf(value));
        }
        return out;
    }

    // --------------------------------------------------------------- options

    private static AnalysisOptions analysisOptions(Map<String, Object> options,
                                                   CancellationToken token) {
        Map<String, Object> analysis = Json.asMap(options.get("analysis"));
        return AnalysisOptions.builder()
                .maxFrames(Json.integer(analysis, "maxFrames", 120))
                .sampleRate(Json.integer(analysis, "sampleRate", 1))
                .pdfDpi(Json.integer(analysis, "pdfDpi", 144))
                .computeFlow(Json.bool(analysis, "computeFlow", true))
                .collectAppearance(Json.bool(analysis, "collectAppearance", true))
                .cancellationToken(token)
                .build();
    }

    private static SceneOptions sceneOptions(Map<String, Object> options,
                                             AnalysisOptions analysis) {
        List<Zone> zones = new ArrayList<>();
        for (Object item : Json.asList(options.get("zones"))) {
            Map<String, Object> zone = Json.asMap(item);
            zones.add(new Zone(Json.str(zone, "id", "zone-" + zones.size()),
                    rect(zone)));
        }
        List<Zone> occupancy = new ArrayList<>();
        for (Object item : Json.asList(options.get("occupancyRegions"))) {
            Map<String, Object> zone = Json.asMap(item);
            occupancy.add(new Zone(Json.str(zone, "id", "region-" + occupancy.size()),
                    rect(zone)));
        }
        List<CrossLine> lines = new ArrayList<>();
        for (Object item : Json.asList(options.get("lines"))) {
            Map<String, Object> line = Json.asMap(item);
            lines.add(new CrossLine(Json.str(line, "id", "line-" + lines.size()),
                    new Point2D(Json.flt(line, "x1", 0), Json.flt(line, "y1", 0)),
                    new Point2D(Json.flt(line, "x2", 0), Json.flt(line, "y2", 0)),
                    Json.bool(line, "entryPositive", true)));
        }
        return SceneOptions.builder().zones(zones).occupancyRegions(occupancy)
                .lines(lines).analysis(analysis).build();
    }

    private static Rect rect(Map<String, Object> map) {
        return new Rect(Json.flt(map, "x1", 0), Json.flt(map, "y1", 0),
                Json.flt(map, "x2", 0), Json.flt(map, "y2", 0));
    }

    private static Map<String, Object> parseOptions(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        return Json.asMap(Json.parse(json));
    }

    // --------------------------------------------------------------- multipart

    private static List<Part> readParts(HttpExchange exchange) throws IOException {
        byte[] body;
        try (var in = exchange.getRequestBody()) {
            body = in.readNBytes((int) Math.min(MAX_UPLOAD + 1, Integer.MAX_VALUE));
        }
        if (body.length > MAX_UPLOAD) {
            throw new IllegalArgumentException("upload exceeds 256 MB");
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.toLowerCase().contains("multipart/form-data")) {
            String name = exchange.getRequestHeaders().getFirst("X-Filename");
            return List.of(new Part("file", name == null ? "upload.bin" : name, body));
        }
        int boundaryIndex = contentType.indexOf("boundary=");
        if (boundaryIndex < 0) {
            throw new IllegalArgumentException("multipart boundary missing");
        }
        String boundary = contentType.substring(boundaryIndex + 9).replace("\"", "").trim();
        byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        List<Part> parts = new ArrayList<>();
        int cursor = 0;
        while (true) {
            int start = indexOf(body, delimiter, cursor);
            if (start < 0) {
                break;
            }
            start += delimiter.length;
            if (start + 1 < body.length && body[start] == '-' && body[start + 1] == '-') {
                break;
            }
            if (start + 1 < body.length && body[start] == '\r' && body[start + 1] == '\n') {
                start += 2;
            }
            int headerEnd = indexOf(body, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1),
                    start);
            if (headerEnd < 0) {
                break;
            }
            String headers = new String(body, start, headerEnd - start,
                    StandardCharsets.ISO_8859_1);
            int contentStart = headerEnd + 4;
            int next = indexOf(body, delimiter, contentStart);
            if (next < 0) {
                next = body.length;
            }
            int contentEnd = next;
            if (contentEnd >= 2 && body[contentEnd - 2] == '\r' && body[contentEnd - 1] == '\n') {
                contentEnd -= 2;
            }
            String name = headerValue(headers, "name");
            String filename = headerValue(headers, "filename");
            byte[] data = new byte[Math.max(0, contentEnd - contentStart)];
            System.arraycopy(body, contentStart, data, 0, data.length);
            parts.add(new Part(name == null ? "file" : name, filename, data));
            cursor = next;
        }
        if (parts.isEmpty()) {
            throw new IllegalArgumentException("empty multipart body");
        }
        return parts;
    }

    private static String headerValue(String headers, String key) {
        for (String line : headers.split("\r\n")) {
            for (String token : line.split(";")) {
                String trimmed = token.trim();
                int eq = trimmed.indexOf('=');
                if (eq > 0 && trimmed.substring(0, eq).trim().equalsIgnoreCase(key)) {
                    String value = trimmed.substring(eq + 1).trim();
                    if (value.startsWith("\"") && value.endsWith("\"")) {
                        value = value.substring(1, value.length() - 1);
                    }
                    return value;
                }
            }
        }
        return null;
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = Math.max(0, from); i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static String safeName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static Path requireFile(Path file) {
        if (file == null) {
            throw new IllegalArgumentException("file upload is required");
        }
        return file;
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> out = new LinkedHashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private void cleanup() {
        long cutoff = System.currentTimeMillis() - JOB_TTL_MILLIS;
        jobs.entrySet().removeIf(entry -> {
            if (entry.getValue().createdAt() >= cutoff) {
                return false;
            }
            deleteQuietly(entry.getValue());
            return true;
        });
    }

    private static void deleteQuietly(Job job) {
        for (Path path : new Path[]{job.first(), job.second()}) {
            if (path == null) {
                continue;
            }
            try {
                Path parent = path.getParent();
                Files.deleteIfExists(path);
                if (parent != null) {
                    Files.deleteIfExists(parent);
                }
            } catch (IOException ignored) {
                // best effort
            }
        }
    }
}
