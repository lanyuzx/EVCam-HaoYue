package com.kooo.evcam.stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;

/**
 * MJPEG 分帧协议正确性测试（不依赖车机）。
 *
 * <p>浏览器 {@code <img src="/stream">} 和 VLC 都按 RFC 2046 multipart 解析，
 * 少一个 CRLF 或长度不对就会黑屏。这里把分帧格式钉死。
 */
public class MjpegFramingTest {

    @Test
    public void frameHasCorrectMultipartHeader() throws Exception {
        byte[] jpg = new byte[]{(byte) 0xFF, (byte) 0xD8, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        byte[] part = MjpegFraming.framePart(jpg);
        String header = new String(part, "ISO-8859-1");

        assertTrue("must start with boundary", header.startsWith("--frame\r\n"));
        assertTrue("must declare jpeg", header.contains("Content-Type: image/jpeg\r\n"));
        assertTrue("length must match jpeg size",
                header.contains("Content-Length: " + jpg.length + "\r\n\r\n"));
    }

    @Test
    public void frameBodyEndsWithCrlf() throws Exception {
        byte[] jpg = new byte[]{1, 2, 3, 4};
        byte[] part = MjpegFraming.framePart(jpg);
        assertEquals('\r', part[part.length - 2]);
        assertEquals('\n', part[part.length - 1]);
    }

    @Test
    public void frameContainsExactJpegBytes() throws Exception {
        byte[] jpg = new byte[]{10, 20, 30, 40, 50};
        byte[] part = MjpegFraming.framePart(jpg);
        String s = new String(part, "ISO-8859-1");
        int bodyStart = s.indexOf("\r\n\r\n") + 4;
        for (int i = 0; i < jpg.length; i++) {
            assertEquals(jpg[i], part[bodyStart + i]);
        }
    }

    @Test
    public void twoFramesConcatenateCorrectly() throws Exception {
        byte[] jpg1 = new byte[]{1, 1, 1};
        byte[] jpg2 = new byte[]{2, 2, 2, 2};
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(MjpegFraming.framePart(jpg1));
        all.write(MjpegFraming.framePart(jpg2));

        String s = new String(all.toByteArray(), "ISO-8859-1");
        int first = s.indexOf("--frame");
        int second = s.indexOf("--frame", first + 1);
        assertTrue("second frame must be findable", second > first);
    }

    @Test
    public void emptyJpegStillValid() throws Exception {
        byte[] part = MjpegFraming.framePart(new byte[0]);
        String header = new String(part, "ISO-8859-1");
        assertTrue(header.contains("Content-Length: 0\r\n\r\n"));
    }

    @Test
    public void contentTypeMatchesBoundary() {
        assertTrue(MjpegFraming.contentType().contains("boundary=" + MjpegFraming.BOUNDARY));
    }
}
