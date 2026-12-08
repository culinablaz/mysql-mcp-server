package io.github.culinablaz.mysqlmcp.ui;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

/**
 * The setup page's icon (the favicon: a database on an indigo-to-sky square), drawn in code so it
 * can be written as PNG, macOS {@code .icns} and Windows {@code .ico} without image files in the jar.
 */
final class AppIcon {

    static {
        // Drawing must never start a GUI toolkit (on macOS that adds a Dock icon).
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "true");
        }
    }

    private AppIcon() {
    }

    /** The icon as a {@code size} x {@code size} PNG. */
    static byte[] png(int size) {
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            g.scale(size / 64.0, size / 64.0);
            g.setPaint(new GradientPaint(0, 0, new Color(0x4f46e5), 64, 64, new Color(0x0ea5e9)));
            g.fill(new RoundRectangle2D.Double(0, 0, 64, 64, 28, 28));
            g.setColor(Color.WHITE);
            g.setStroke(new BasicStroke(4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.draw(new Ellipse2D.Double(18, 14, 28, 12));
            Path2D body = new Path2D.Double();
            body.moveTo(18, 20);
            body.lineTo(18, 44);
            body.curveTo(18, 47.3, 24.3, 50, 32, 50);
            body.curveTo(39.7, 50, 46, 47.3, 46, 44);
            body.lineTo(46, 20);
            g.draw(body);
            Path2D middle = new Path2D.Double();
            middle.moveTo(18, 32);
            middle.curveTo(18, 35.3, 24.3, 38, 32, 38);
            middle.curveTo(39.7, 38, 46, 35.3, 46, 32);
            g.draw(middle);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ImageIO.write(image, "png", out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /** A macOS icon file with PNG images (128, 256 and 512 pixels). */
    static byte[] icns() {
        List<byte[]> entries = new ArrayList<>();
        entries.add(icnsEntry("ic07", png(128)));
        entries.add(icnsEntry("ic08", png(256)));
        entries.add(icnsEntry("ic09", png(512)));
        int length = 8 + entries.stream().mapToInt(e -> e.length).sum();
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.BIG_ENDIAN);
        b.put("icns".getBytes(StandardCharsets.US_ASCII)).putInt(length);
        entries.forEach(b::put);
        return b.array();
    }

    private static byte[] icnsEntry(String type, byte[] png) {
        ByteBuffer b = ByteBuffer.allocate(8 + png.length).order(ByteOrder.BIG_ENDIAN);
        b.put(type.getBytes(StandardCharsets.US_ASCII)).putInt(8 + png.length).put(png);
        return b.array();
    }

    /** A Windows icon file with PNG images (16 to 256 pixels), as Windows Vista and later read them. */
    static byte[] ico() {
        int[] sizes = {16, 32, 48, 256};
        List<byte[]> images = new ArrayList<>();
        for (int size : sizes) {
            images.add(png(size));
        }
        int offset = 6 + 16 * sizes.length;
        int length = offset + images.stream().mapToInt(i -> i.length).sum();
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 0).putShort((short) 1).putShort((short) sizes.length);
        for (int i = 0; i < sizes.length; i++) {
            int size = sizes[i];
            b.put((byte) (size >= 256 ? 0 : size)).put((byte) (size >= 256 ? 0 : size));
            b.put((byte) 0).put((byte) 0).putShort((short) 1).putShort((short) 32);
            b.putInt(images.get(i).length).putInt(offset);
            offset += images.get(i).length;
        }
        images.forEach(b::put);
        return b.array();
    }
}
