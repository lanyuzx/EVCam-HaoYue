package com.kooo.evcam.stream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * MJPEG multipart 分帧工具（纯逻辑，不依赖 NanoHTTPD 或 Android）。
 *
 * <p>浏览器 {@code <img src="/stream">} 和 VLC 都按 RFC 2046 multipart 解析，
 * 分帧格式错一个字节就黑屏，所以单独拆出来便于钉死和测试。
 */
public final class MjpegFraming {

    /** multipart 边界，须与 Content-Type 里的 boundary 一致。 */
    public static final String BOUNDARY = "frame";

    private MjpegFraming() {}

    /** 完整的 multipart Content-Type。 */
    public static String contentType() {
        return "multipart/x-mixed-replace; boundary=" + BOUNDARY;
    }

    /**
     * 按 MJPEG multipart 格式封装一帧。
     *
     * <p>格式：
     * {@code --BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: N\r\n\r\n<JPEG>\r\n}
     *
     * @param jpg 完整 JPEG 字节
     * @return 可直接写入 socket 的分帧字节
     */
    public static byte[] framePart(byte[] jpg) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(64 + jpg.length);
        frame.write(("--" + BOUNDARY + "\r\n").getBytes());
        frame.write("Content-Type: image/jpeg\r\n".getBytes());
        frame.write(("Content-Length: " + jpg.length + "\r\n\r\n").getBytes());
        frame.write(jpg);
        frame.write("\r\n".getBytes());
        return frame.toByteArray();
    }
}
