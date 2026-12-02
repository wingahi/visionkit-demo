package com.wgh.visionkit.demo;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.jcodec.api.awt.AWTSequenceEncoder;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Generates the deterministic material set used by {@link MaterialsVerifier}.
 *
 * <p>Every file is synthetic and reproducible. Videos are H.264 MP4 encoded with
 * the same JCodec path the media layer decodes, images are PNG, the document is
 * a PDF with a real text layer, and the text file exercises paragraph splitting.
 * Run with {@code java ... TestMaterialsGenerator [outputDir]}.</p>
 */
public final class TestMaterialsGenerator {
    private TestMaterialsGenerator() {
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args.length > 0 ? args[0] : "test-materials");
        Path videos = Files.createDirectories(root.resolve("videos"));
        Path images = Files.createDirectories(root.resolve("images"));
        Path pdf = Files.createDirectories(root.resolve("pdf"));
        Path text = Files.createDirectories(root.resolve("text"));

        writeVideo(videos.resolve("walk-a.mp4"), false);
        writeVideo(videos.resolve("walk-b.mp4"), true);
        writeUnsupportedVideo(videos.resolve("walk-a.mp4"),
                videos.resolve("unsupported-hevc.mp4"));
        writeObjects(images.resolve("objects.png"));
        writeCompare(images.resolve("compare-a.png"), false);
        writeCompare(images.resolve("compare-b.png"), true);
        writeSurface(images.resolve("surface-defect.png"));
        writePageWithoutText(images.resolve("page-without-text.png"));
        writePdf(pdf.resolve("report.pdf"));
        writeText(text.resolve("notes.txt"));

        System.out.println("test materials written to " + root.toAbsolutePath());
    }

    // ---------------------------------------------------------------- videos

    private static void writeVideo(Path file, boolean variant) throws Exception {
        AWTSequenceEncoder encoder = AWTSequenceEncoder.createSequenceEncoder(file.toFile(), 10);
        for (int frame = 0; frame < 40; frame++) {
            BufferedImage image = background(200, 150);
            Graphics2D g = image.createGraphics();
            // A red target that loiters for one second, then walks to the right.
            int redX;
            if (frame < 10) {
                redX = 20 + (frame % 2) * 2;
            } else {
                redX = 20 + (frame - 10) * (variant ? 5 : 4);
            }
            g.setColor(new Color(255, 0, 0));
            g.fillRect(redX, 55, 24, 30);
            // A static marker in a different tone.
            g.setColor(new Color(0, 0, 255));
            g.fillRect(170, 20, 16, 16);
            // Variant B gains a second object moving through the lower band.
            if (variant && frame >= 10) {
                int greenX = 110 + (frame - 10) * 3;
                if (greenX < 182) {
                    g.setColor(new Color(255, 0, 255));
                    g.fillRect(greenX, 106, 16, 16);
                }
            }
            g.dispose();
            encoder.encodeImage(image);
        }
        encoder.finish();
    }

    private static BufferedImage background(int width, int height) {
        BufferedImage image = new BufferedImage(width, height,
                BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(233, 233, 233));
        g.fillRect(0, 0, width, height);
        // Static texture gives the optical-flow grid real corners.
        g.setColor(new Color(150, 150, 150));
        for (int x = 20; x < width - 10; x += 40) {
            for (int y = 20; y < height - 10; y += 40) {
                g.fillRect(x, y, 5, 5);
            }
        }
        // Static gate line marker at x=100.
        g.setColor(new Color(160, 160, 160));
        g.setStroke(new BasicStroke(2f));
        g.drawLine(100, 0, 100, height);
        g.dispose();
        return image;
    }

    private static void writeUnsupportedVideo(Path source, Path target) throws Exception {
        byte[] bytes = Files.readAllBytes(source);
        for (int i = 0; i + 4 <= bytes.length; i++) {
            if (bytes[i] == 'a' && bytes[i + 1] == 'v' && bytes[i + 2] == 'c'
                    && bytes[i + 3] == '1') {
                bytes[i] = 'h';
                bytes[i + 1] = 'v';
                bytes[i + 2] = 'c';
                bytes[i + 3] = '1';
            }
        }
        Files.write(target, bytes);
    }

    // ---------------------------------------------------------------- images

    private static void writeObjects(Path file) throws Exception {
        BufferedImage image = raster(160, 120);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(210, 30, 30));
        g.fillRect(20, 20, 20, 20);
        g.fillRect(100, 20, 20, 20);
        g.setColor(new Color(30, 60, 210));
        g.fillRect(60, 80, 20, 20);
        g.setColor(new Color(20, 20, 20));
        g.setStroke(new BasicStroke(2f));
        g.drawLine(10, 108, 150, 108);
        g.dispose();
        ImageIO.write(image, "png", file.toFile());
    }

    private static void writeCompare(Path file, boolean variant) throws Exception {
        BufferedImage image = raster(160, 120);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(210, 30, 30));
        g.fillRect(variant ? 30 : 20, 20, 20, 20);
        g.setColor(new Color(30, 60, 210));
        g.fillRect(100, 20, 20, 20);
        if (variant) {
            g.setColor(new Color(30, 170, 60));
            g.fillRect(60, 80, 20, 20);
        }
        g.dispose();
        ImageIO.write(image, "png", file.toFile());
    }

    private static void writeSurface(Path file) throws Exception {
        BufferedImage image = new BufferedImage(200, 150, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(200, 200, 200));
        g.fillRect(0, 0, 200, 150);
        g.setColor(new Color(60, 60, 60));
        g.fillRect(70, 60, 22, 18);
        g.setColor(new Color(120, 120, 120));
        g.drawLine(40, 100, 150, 104);
        g.dispose();
        ImageIO.write(image, "png", file.toFile());
    }

    private static void writePageWithoutText(Path file) throws Exception {
        BufferedImage image = raster(300, 400);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(70, 70, 70));
        g.fillRect(40, 40, 220, 18);
        g.setColor(new Color(110, 110, 110));
        for (int row = 0; row < 8; row++) {
            g.fillRect(40, 90 + row * 30, 220 - row * 8, 8);
        }
        g.setColor(new Color(90, 90, 90));
        g.setStroke(new BasicStroke(2f));
        g.drawRect(40, 90, 220, 120);
        g.drawLine(40, 120, 260, 120);
        g.drawLine(40, 150, 260, 150);
        g.dispose();
        ImageIO.write(image, "png", file.toFile());
    }

    private static BufferedImage raster(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(new Color(250, 250, 250));
        g.fillRect(0, 0, width, height);
        g.dispose();
        return image;
    }

    // ------------------------------------------------------------------- pdf

    private static void writePdf(Path file) throws Exception {
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            document.addPage(page);
            try (PDPageContentStream content = new PDPageContentStream(document, page)) {
                line(content, "VisionKit Materials Report", 72, 760, 26,
                        Standard14Fonts.FontName.HELVETICA_BOLD);
                line(content, "This paragraph describes the layout module.", 72, 700, 11,
                        Standard14Fonts.FontName.HELVETICA);
                line(content, "It contains two body lines for the reading order.", 72, 684, 11,
                        Standard14Fonts.FontName.HELVETICA);
                line(content, "Footer", 72, 80, 9, Standard14Fonts.FontName.HELVETICA);
            }
            document.save(file.toFile());
        }
    }

    private static void line(PDPageContentStream content, String text, float x, float y,
                             float size, Standard14Fonts.FontName font) throws Exception {
        content.beginText();
        content.setFont(new PDType1Font(font), size);
        content.newLineAtOffset(x, y);
        content.showText(text);
        content.endText();
    }

    // ------------------------------------------------------------------ text

    private static void writeText(Path file) throws Exception {
        StringBuilder longParagraph = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            longParagraph.append("This sentence describes the foreground module. ");
        }
        String text = "VisionKit Materials Report\n\n" + longParagraph
                + "\n\nSecond paragraph with fewer words.";
        Files.writeString(file, text);
    }
}
