package com.wgh.visionkit.demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.wgh.visionkit.anomaly.RpcaConfig;
import com.wgh.visionkit.anomaly.RpcaDetector;
import com.wgh.visionkit.anomaly.RpcaResult;
import com.wgh.visionkit.api.Detection;
import com.wgh.visionkit.api.ErrorCode;
import com.wgh.visionkit.api.ImageFrame;
import com.wgh.visionkit.api.LineSegment;
import com.wgh.visionkit.api.LinearAlgebraBackend;
import com.wgh.visionkit.api.Mask;
import com.wgh.visionkit.api.PageSize;
import com.wgh.visionkit.api.PixelFormat;
import com.wgh.visionkit.api.Point2D;
import com.wgh.visionkit.api.Rect;
import com.wgh.visionkit.api.Track;
import com.wgh.visionkit.api.TrackEvent;
import com.wgh.visionkit.api.VisionException;
import com.wgh.visionkit.layout.LayoutAnalyzer;
import com.wgh.visionkit.layout.LayoutConfig;
import com.wgh.visionkit.layout.LayoutInput;
import com.wgh.visionkit.layout.LayoutResult;
import com.wgh.visionkit.layout.PageLayout;
import com.wgh.visionkit.layout.ReadingOrderMode;
import com.wgh.visionkit.layout.Region;
import com.wgh.visionkit.layout.Table;
import com.wgh.visionkit.layout.TableCell;
import com.wgh.visionkit.layout.TextBlock;
import com.wgh.visionkit.mot.MotConfig;
import com.wgh.visionkit.mot.MotResult;
import com.wgh.visionkit.mot.MotTracker;
import com.wgh.visionkit.segmentation.Blob;
import com.wgh.visionkit.segmentation.Mog2Config;
import com.wgh.visionkit.segmentation.Mog2ForegroundSegmenter;
import com.wgh.visionkit.segmentation.SegmentationResult;
import com.wgh.visionkit.spi.VisionBackend;
import com.wgh.visionkit.spi.VisionBackends;
import com.wgh.visionkit.temporal.ChangePoint;
import com.wgh.visionkit.temporal.ChangePointConfig;
import com.wgh.visionkit.temporal.ChangePointDetector;
import com.wgh.visionkit.temporal.ChangePointResult;
import com.wgh.visionkit.temporal.CostModel;
import com.wgh.visionkit.temporal.FeatureSeries;
import com.wgh.visionkit.temporal.Segment;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Local debug console for visionkit.
 *
 * <p>The server exposes the five core capabilities over a tiny JSON API and
 * serves one static page. Algorithms are always invoked through the
 * {@code com.wgh.visionkit} artifact; the page only prepares inputs and draws
 * the returned structures.</p>
 */
public final class DemoServer {

    public static void main(String[] args) throws IOException {
        int port = 8080;
        if (args.length > 0) {
            port = Integer.parseInt(args[0]);
        }
        DemoServer demo = new DemoServer();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", demo::serveStatic);
        server.createContext("/api/mot", exchange -> demo.api(exchange, demo::mot));
        server.createContext("/api/layout", exchange -> demo.api(exchange, demo::layout));
        server.createContext("/api/foreground", exchange -> demo.api(exchange, demo::foreground));
        server.createContext("/api/changepoint", exchange -> demo.api(exchange, demo::changepoint));
        server.createContext("/api/rpca", exchange -> demo.api(exchange, demo::rpca));
        LayersApi layers = new LayersApi();
        server.createContext("/api/layers", layers::handle);
        server.createContext("/api/materials", demo::materials);
        server.setExecutor(Executors.newFixedThreadPool(8));
        server.start();
        System.out.println("visionkit demo running at http://127.0.0.1:" + port);
    }

    @FunctionalInterface
    private interface ApiHandler {
        Object handle(Map<String, Object> request);
    }

    // ---------------------------------------------------------------- HTTP

    private void api(HttpExchange exchange, ApiHandler handler) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                respond(exchange, 405, error("INVALID_INPUT", "POST required", Map.of(), false));
                return;
            }
            byte[] raw = exchange.getRequestBody().readAllBytes();
            Object parsed = raw.length == 0 ? Map.of() : Json.parse(new String(raw, StandardCharsets.UTF_8));
            Map<String, Object> request = Json.asMap(parsed);
            respond(exchange, 200, ok(handler.handle(request)));
        } catch (VisionException e) {
            respond(exchange, 400, error(e.code().name(), e.getMessage(), e.context(), e.retryable()));
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, error(ErrorCode.INVALID_INPUT.name(), e.getMessage(), Map.of(), false));
        } catch (Throwable e) {
            e.printStackTrace();
            respond(exchange, 500,
                    error(ErrorCode.INTERNAL.name(), e.getClass().getSimpleName() + ": " + e.getMessage(),
                            Map.of("stackTop", String.valueOf(e.getStackTrace().length > 0
                                    ? e.getStackTrace()[0] : null)), false));
        }
    }

    /**
     * Runs {@link MaterialsVerifier} against the test-material directory and
     * returns its PASS/FAIL report. This lets the demo itself prove every
     * upper-level capability against the shipped materials.
     */
    private void materials(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, error(ErrorCode.INVALID_INPUT.name(), "GET required",
                    Map.of(), false));
            return;
        }
        try {
            Path root = Path.of(System.getProperty("visionkit.materials", "test-materials"));
            MaterialsVerifier.Report report = MaterialsVerifier.verify(root);
            respond(exchange, 200, MaterialsVerifier.asJson(report));
        } catch (Throwable e) {
            e.printStackTrace();
            respond(exchange, 500, error(ErrorCode.INTERNAL.name(),
                    e.getClass().getSimpleName() + ": " + e.getMessage(), Map.of(), false));
        }
    }

    private void serveStatic(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if ("/health".equals(path) || "/api/health".equals(path)) {
            respond(exchange, 200, map(
                    "ok", true,
                    "service", "visionkit-demo",
                    "backends", backendNames()));
            return;
        }
        if ("/".equals(path) || "/index.html".equals(path)) {
            try (InputStream in = DemoServer.class.getResourceAsStream("/static/index.html")) {
                if (in == null) {
                    respond(exchange, 500, error(ErrorCode.INTERNAL.name(), "index.html not found", Map.of(), false));
                    return;
                }
                byte[] body = in.readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
            return;
        }
        if ("/layers".equals(path) || "/layers.html".equals(path)) {
            try (InputStream in = DemoServer.class.getResourceAsStream("/static/layers.html")) {
                if (in == null) {
                    respond(exchange, 500, error(ErrorCode.INTERNAL.name(), "layers.html not found", Map.of(), false));
                    return;
                }
                byte[] body = in.readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
            return;
        }
        respond(exchange, 404, error("NOT_FOUND", "no route " + path, Map.of(), false));
    }

    static void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] data = Json.write(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, data.length == 0 ? -1 : data.length);
        if (data.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(data);
            }
        }
    }

    private static List<Object> backendNames() {
        List<Object> names = new ArrayList<>();
        for (VisionBackend backend : VisionBackends.registry().available()) {
            names.add(backend.name());
        }
        return names;
    }

    // ---------------------------------------------------------------- MOT

    private Object mot(Map<String, Object> request) {
        Map<String, Object> params = Json.asMap(request.get("params"));
        MotConfig config = new MotConfig(
                Json.integer(params, "maxAge", 30),
                Json.integer(params, "minHits", 3),
                Json.flt(params, "iouThreshold", 0.3f),
                Json.flt(params, "lowScoreThreshold", 0.1f),
                Json.bool(params, "useByteTrack", true),
                Json.bool(params, "useOcSort", false),
                Json.integer(params, "maxTracks", 1024));

        List<Object> inputFrames = Json.asList(request.get("frames"));
        List<Object> outputFrames = new ArrayList<>();
        int maxTrackId = 0;
        int dropped = 0;

        MotTracker tracker = new MotTracker(config);
        try {
            for (int index = 0; index < inputFrames.size(); index++) {
                Map<String, Object> frame = Json.asMap(inputFrames.get(index));
                long frameId = Json.longVal(frame, "frameId", index);
                long timestamp = Json.longVal(frame, "timestampNanos", index * 33_333_333L);
                List<Detection> detections = new ArrayList<>();
                for (Object item : Json.asList(frame.get("detections"))) {
                    Map<String, Object> d = Json.asMap(item);
                    detections.add(new Detection(
                            Json.flt(d, "x1", 0f),
                            Json.flt(d, "y1", 0f),
                            Json.flt(d, "x2", 0f),
                            Json.flt(d, "y2", 0f),
                            Json.flt(d, "score", 1f),
                            Json.integer(d, "classId", -1)));
                }
                MotResult result = tracker.update(frameId, timestamp, detections);
                for (Track track : result.tracks()) {
                    maxTrackId = Math.max(maxTrackId, track.trackId());
                }
                dropped += result.droppedDetections();
                outputFrames.add(map(
                        "frameId", frameId,
                        "tracks", tracksJson(result.tracks()),
                        "events", eventsJson(result.events()),
                        "droppedDetections", result.droppedDetections()));
            }
        } finally {
            tracker.close();
        }
        return map(
                "frames", outputFrames,
                "trackCount", maxTrackId,
                "droppedDetections", dropped,
                "config", motConfigJson(config));
    }

    private static List<Object> tracksJson(List<Track> tracks) {
        List<Object> out = new ArrayList<>(tracks.size());
        for (Track track : tracks) {
            out.add(map(
                    "trackId", track.trackId(),
                    "bbox", rectJson(track.bbox()),
                    "score", track.score(),
                    "classId", track.classId(),
                    "state", track.state().name(),
                    "age", track.age(),
                    "hits", track.hits(),
                    "lastSeenNanos", track.lastSeenNanos()));
        }
        return out;
    }

    private static List<Object> eventsJson(List<TrackEvent> events) {
        List<Object> out = new ArrayList<>(events.size());
        for (TrackEvent event : events) {
            out.add(map(
                    "type", event.type().name(),
                    "trackId", event.trackId(),
                    "frameId", event.frameId(),
                    "timestampNanos", event.timestampNanos()));
        }
        return out;
    }

    private static Object motConfigJson(MotConfig config) {
        return map(
                "maxAge", config.maxAge(),
                "minHits", config.minHits(),
                "iouThreshold", config.iouThreshold(),
                "lowScoreThreshold", config.lowScoreThreshold(),
                "useByteTrack", config.useByteTrack(),
                "useOcSort", config.useOcSort(),
                "maxTracks", config.maxTracks());
    }

    // ------------------------------------------------------------- Layout

    private Object layout(Map<String, Object> request) {
        Map<String, Object> pageMap = Json.asMap(request.get("page"));
        PageSize page = new PageSize(
                Json.integer(pageMap, "width", 600),
                Json.integer(pageMap, "height", 800));

        List<TextBlock> textBlocks = new ArrayList<>();
        for (Object item : Json.asList(request.get("textBlocks"))) {
            Map<String, Object> b = Json.asMap(item);
            textBlocks.add(new TextBlock(
                    Json.str(b, "text", ""),
                    rectOf(b),
                    Json.flt(b, "fontSize", 12f),
                    Json.flt(b, "confidence", 1f)));
        }

        List<LineSegment> rules = new ArrayList<>();
        for (Object item : Json.asList(request.get("rules"))) {
            Map<String, Object> r = Json.asMap(item);
            rules.add(new LineSegment(
                    new Point2D(Json.flt(r, "x1", 0f), Json.flt(r, "y1", 0f)),
                    new Point2D(Json.flt(r, "x2", 0f), Json.flt(r, "y2", 0f)),
                    Json.flt(r, "thickness", 1f)));
        }

        List<Rect> imageBlocks = new ArrayList<>();
        for (Object item : Json.asList(request.get("imageBlocks"))) {
            imageBlocks.add(rectOf(Json.asMap(item)));
        }

        Map<String, Object> params = Json.asMap(request.get("params"));
        LayoutConfig config = new LayoutConfig(
                Json.flt(params, "minRegionArea", 1f),
                Json.flt(params, "xyCutMinGap", 8f),
                ReadingOrderMode.valueOf(Json.str(params, "readingOrderMode", "XY_CUT")),
                Json.bool(params, "detectTables", true),
                Json.integer(params, "maxRegions", 4096));

        LayoutResult result = new LayoutAnalyzer().analyze(
                new LayoutInput(page, textBlocks, rules, imageBlocks), config);
        return map(
                "page", map("width", page.width(), "height", page.height()),
                "pages", pagesJson(result.pages()),
                "warnings", warningsJson(result));
    }

    private static List<Object> pagesJson(List<PageLayout> pages) {
        List<Object> out = new ArrayList<>(pages.size());
        for (PageLayout page : pages) {
            List<Object> regions = new ArrayList<>();
            for (Region region : page.regions()) {
                regions.add(map(
                        "regionId", region.regionId(),
                        "bbox", rectJson(region.bbox()),
                        "type", region.type().name(),
                        "confidence", region.confidence()));
            }
            List<Object> tables = new ArrayList<>();
            for (Table table : page.tables()) {
                List<Object> cells = new ArrayList<>();
                for (TableCell cell : table.cells()) {
                    cells.add(map(
                            "row", cell.row(),
                            "col", cell.col(),
                            "rowSpan", cell.rowSpan(),
                            "colSpan", cell.colSpan(),
                            "text", cell.text(),
                            "bbox", rectJson(cell.bbox())));
                }
                tables.add(map(
                        "bbox", rectJson(table.bbox()),
                        "rows", table.rows(),
                        "cols", table.cols(),
                        "cells", cells));
            }
            out.add(map(
                    "pageNo", page.pageNo(),
                    "regions", regions,
                    "readingOrder", new ArrayList<Object>(page.readingOrder()),
                    "tables", tables));
        }
        return out;
    }

    private static List<Object> warningsJson(LayoutResult result) {
        List<Object> out = new ArrayList<>();
        result.warnings().forEach(w -> out.add(map(
                "code", w.code(),
                "message", w.message(),
                "bbox", w.bbox() == null ? null : rectJson(w.bbox()))));
        return out;
    }

    // --------------------------------------------------------- Foreground

    private Object foreground(Map<String, Object> request) {
        Map<String, Object> params = Json.asMap(request.get("params"));
        Mog2Config config = new Mog2Config(
                Json.integer(params, "history", 500),
                Json.flt(params, "varThreshold", 16f),
                Json.bool(params, "detectShadows", true),
                Json.flt(params, "learningRate", 0.01f),
                Json.integer(params, "minBlobArea", 20),
                Json.integer(params, "maxBlobArea", 0),
                Json.bool(params, "useGrabCutRefinement", false));

        List<Object> inputFrames = Json.asList(request.get("frames"));
        List<Object> masks = new ArrayList<>();
        List<Object> scores = new ArrayList<>();
        List<Object> blobsPerFrame = new ArrayList<>();
        int width = 0;
        int height = 0;
        Object backend = null;

        Mog2ForegroundSegmenter segmenter = new Mog2ForegroundSegmenter(config);
        try {
            for (int index = 0; index < inputFrames.size(); index++) {
                Map<String, Object> frameMap = Json.asMap(inputFrames.get(index));
                ImageFrame frame = frame(frameMap, index, index * 33_333_333L);
                width = frame.width();
                height = frame.height();
                SegmentationResult result = segmenter.update(frame);
                masks.add(packMask(result.foreground()));
                scores.add(result.sceneChangeScore());
                blobsPerFrame.add(blobsJson(result.blobs()));
                backend = map(
                        "name", result.backend().name(),
                        "version", result.backend().version(),
                        "native", result.backend().nativeBackend());
            }
        } finally {
            segmenter.close();
        }
        return map(
                "width", width,
                "height", height,
                "frameCount", inputFrames.size(),
                "masks", masks,
                "scores", scores,
                "blobs", blobsPerFrame,
                "backend", backend,
                "note", "MOG2 首帧只初始化背景模型，因此第 0 帧掩码必为空。");
    }

    private static List<Object> blobsJson(List<Blob> blobs) {
        List<Object> out = new ArrayList<>(blobs.size());
        for (Blob blob : blobs) {
            out.add(map(
                    "bbox", rectJson(blob.bbox()),
                    "area", blob.area(),
                    "centroid", map("x", blob.centroid().x(), "y", blob.centroid().y())));
        }
        return out;
    }

    // -------------------------------------------------------- Change point

    private Object changepoint(Map<String, Object> request) {
        List<Object> rows = Json.asList(request.get("series"));
        if (rows.isEmpty()) {
            throw new VisionException(ErrorCode.INVALID_INPUT, "series is empty");
        }
        double[][] values = new double[rows.size()][];
        for (int i = 0; i < rows.size(); i++) {
            Object row = rows.get(i);
            if (row instanceof List<?> list) {
                values[i] = new double[list.size()];
                for (int d = 0; d < list.size(); d++) {
                    values[i][d] = toDouble(list.get(d));
                }
            } else {
                values[i] = new double[]{toDouble(row)};
            }
        }
        List<Object> timestampRows = Json.asList(request.get("timestamps"));
        long[] timestamps = new long[values.length];
        for (int i = 0; i < timestamps.length; i++) {
            timestamps[i] = i < timestampRows.size() ? toLong(timestampRows.get(i)) : i;
        }

        Map<String, Object> params = Json.asMap(request.get("params"));
        ChangePointConfig config = new ChangePointConfig(
                Json.dbl(params, "penalty", 10.0),
                Json.integer(params, "minSegmentLength", 2),
                CostModel.valueOf(Json.str(params, "costModel", "L2")),
                Json.integer(params, "maxChangePoints", 100));

        ChangePointResult result = new ChangePointDetector()
                .detect(FeatureSeries.of(values, timestamps), config);

        List<Object> changePoints = new ArrayList<>();
        for (ChangePoint point : result.changePoints()) {
            changePoints.add(map(
                    "index", point.index(),
                    "timestamp", point.timestamp(),
                    "score", point.score()));
        }
        List<Object> segments = new ArrayList<>();
        for (Segment segment : result.segments()) {
            segments.add(map(
                    "startIndex", segment.startIndex(),
                    "endIndex", segment.endIndex(),
                    "score", segment.score()));
        }
        return map(
                "length", values.length,
                "dimension", values[0].length,
                "changePoints", changePoints,
                "segments", segments);
    }

    // ---------------------------------------------------------------- RPCA

    private Object rpca(Map<String, Object> request) {
        Map<String, Object> imageMap = Json.asMap(request.get("image"));
        ImageFrame image = frame(imageMap, 0, 0);
        Map<String, Object> params = Json.asMap(request.get("params"));
        RpcaConfig config = new RpcaConfig(
                Json.integer(params, "tileSize", 32),
                Json.dbl(params, "lambda", -1.0),
                Json.integer(params, "maxIterations", 100),
                Json.dbl(params, "tolerance", 1e-6),
                Json.dbl(params, "threshold", 12.0),
                Json.integer(params, "minDefectArea", 10),
                LinearAlgebraBackend.valueOf(Json.str(params, "linearAlgebra", "PURE_JAVA")));

        RpcaResult result = new RpcaDetector().detect(image, config);
        return map(
                "imageScore", result.imageScore(),
                "defectMask", packMask(result.defectMask()),
                "blobs", blobsJson(result.blobs()),
                "sparseEnergy", result.sparseEnergy(),
                "iterations", result.iterations(),
                "converged", result.converged(),
                "backend", map(
                        "name", result.backend().name(),
                        "version", result.backend().version(),
                        "native", result.backend().nativeBackend()),
                "width", image.width(),
                "height", image.height());
    }

    // ------------------------------------------------------------- Shared

    private static ImageFrame frame(Map<String, Object> map, long frameId, long timestamp) {
        int width = Json.integer(map, "width", -1);
        int height = Json.integer(map, "height", -1);
        String formatName = Json.str(map, "format", "GRAY8");
        PixelFormat format;
        try {
            format = PixelFormat.valueOf(formatName);
        } catch (IllegalArgumentException e) {
            throw new VisionException(ErrorCode.UNSUPPORTED_FORMAT, "unsupported pixel format " + formatName);
        }
        String encoded = Json.str(map, "data", "");
        byte[] data;
        try {
            data = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new VisionException(ErrorCode.INVALID_IMAGE, "image data is not valid base64");
        }
        int stride = width * format.bytesPerPixel();
        if (width <= 0 || height <= 0 || stride <= 0 || data.length < stride * height) {
            throw new VisionException(ErrorCode.INVALID_IMAGE,
                    "image buffer does not match " + width + "x" + height + " " + formatName);
        }
        return ImageFrame.wrap(width, height, stride, format, ByteBuffer.wrap(data), frameId, timestamp);
    }

    private static Rect rectOf(Map<String, Object> map) {
        return new Rect(
                Json.flt(map, "x1", 0f),
                Json.flt(map, "y1", 0f),
                Json.flt(map, "x2", 0f),
                Json.flt(map, "y2", 0f));
    }

    private static Map<String, Object> rectJson(Rect rect) {
        if (rect == null) {
            return null;
        }
        return map(
                "x1", rect.x1(),
                "y1", rect.y1(),
                "x2", rect.x2(),
                "y2", rect.y2(),
                "width", rect.width(),
                "height", rect.height());
    }

    private static String packMask(Mask mask) {
        int width = mask.width();
        int height = mask.height();
        int total = width * height;
        byte[] packed = new byte[(total + 7) / 8];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (mask.get(x, y)) {
                    int index = y * width + x;
                    packed[index >> 3] |= (byte) (1 << (index & 7));
                }
            }
        }
        return Base64.getEncoder().encodeToString(packed);
    }

    private static double toDouble(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new VisionException(ErrorCode.INVALID_INPUT, "series value is not numeric: " + value);
        }
    }

    private static long toLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return (long) Double.parseDouble(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            throw new VisionException(ErrorCode.INVALID_INPUT, "timestamp is not numeric: " + value);
        }
    }

    static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            out.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return out;
    }

    static Map<String, Object> ok(Object result) {
        return map("ok", true, "result", result);
    }

    static Map<String, Object> error(String code, String message,
                                              Map<String, Object> context, boolean retryable) {
        return map(
                "ok", false,
                "code", code,
                "message", message,
                "context", context == null ? Map.of() : context,
                "retryable", retryable);
    }
}
