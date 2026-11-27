package com.kooo.evcam;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 把 EVS 的一路 YUYV 原始帧编码成 MP4。
 *
 * 不依赖 Camera2，也不依赖 SurfaceTexture：
 *   YUYV -> NV12/I420 -> MediaCodec(H.265/H.264) -> MediaMuxer
 *
 * 默认优先 H.265/HEVC：同画质下码率约为 H.264 的 55%，一小时录制空间
 * 可从约 7.2GB 降到约 4GB。编码器不可用或用户强制兼容模式时回退 H.264。
 *
 * 分段、目录、命名由 {@link EvsRecordingManager} 统一控制，
 * 存储清理复用 EVCam 现有的 {@link StorageCleanupManager}。
 */
public class EvsVideoRecorder {

    private static final String TAG = "EvsVideoRecorder";

    private static final String MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    /** HEVC 同画质码率约为 H.264 的 55%。 */
    private static final float HEVC_BITRATE_RATIO = 0.55f;
    // 每路队列 6 帧吸收编码抖动；帧缓冲由共享 EvsFramePool 统一管理。
    private static final long MIN_VALID_FILE_SIZE = 1024;

    private static final int COLOR_NV12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar; // 21
    private static final int COLOR_I420 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;     // 19

    // 画质参数在 applyQualityConfig() 中按设置刷新，下个分段生效。
    private String mime = MIME_AVC;
    private int bitrate = 4_000_000;
    /** H.264 目标码率；HEVC 失败回退时用它。 */
    private int h264Bitrate = 4_000_000;
    private int frameRate = 10;
    private int iFrameIntervalSec = 2;
    private long minFrameIntervalNs = 100_000_000L;
    /** HEVC 探测只做一次，避免每个分段都枚举编码器。 */
    private static volatile Boolean sHevcEncoderAvailable;

    private final Context context;
    private final String position;
    private final int width;
    private final int height;

    private HandlerThread thread;
    private Handler handler;

    private MediaCodec encoder;
    private MediaMuxer muxer;
    private int trackIndex = -1;
    private boolean muxerStarted = false;
    private File currentFile;
    private long segmentStartNs;

    private final ArrayBlockingQueue<EvsFrame> queue = new ArrayBlockingQueue<>(6);
    private byte[] nv12;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private volatile long droppedFrames;
    private volatile long lastDropLogAt;
    private int colorFormat = COLOR_NV12;
    private volatile boolean running;
    /** 固定 PTS：把每个编码帧量化到 1/frameRate 的时间槽，消除输入抖动。 */
    private long lastPtsSlot = -1;
    private long firstPtsSlot = -1;

    public EvsVideoRecorder(Context context, String position, int width, int height) {
        this.context = context.getApplicationContext();
        this.position = position;
        this.width = width;
        this.height = height;
        applyQualityConfig();
        nv12 = new byte[width * height * 3 / 2];
    }

    /**
     * 读取当前 EVS 画质设置（daemon 10fps）：
     *   标准：H.264 2Mbps / HEVC 1.1Mbps，10fps，2 秒 I 帧
     *   清晰：H.264 4Mbps / HEVC 2.2Mbps，10fps，2 秒 I 帧（默认）
     *   证据：H.264 6Mbps / HEVC 3.3Mbps，10fps，1 秒 I 帧
     * HEVC 同画质约省 45% 空间；用户开启「强制 H.264 兼容」或车机无
     * HEVC 硬编时自动回退，保证老设备仍能录。
     * 分段切换时会重新调用，设置改完下个分段生效。
     */
    private void applyQualityConfig() {
        int quality = new AppConfig(context).getEvsQuality();
        int h264Target;
        switch (quality) {
            case AppConfig.EVS_QUALITY_EVIDENCE:
                h264Target = 6_000_000;
                frameRate = 10;
                iFrameIntervalSec = 1;
                break;
            case AppConfig.EVS_QUALITY_CLEAR:
                h264Target = 4_000_000;
                frameRate = 10;
                // GOP 2s：减少关键帧开销，同码率下画面更稳。
                iFrameIntervalSec = 2;
                break;
            case AppConfig.EVS_QUALITY_STANDARD:
            default:
                h264Target = 2_000_000;
                frameRate = 10;
                iFrameIntervalSec = 2;
                break;
        }
        h264Bitrate = h264Target;

        boolean preferHevc = !new AppConfig(context).isForceH264Encoding();
        boolean hevc = preferHevc && isHevcEncoderAvailable();
        mime = hevc ? MIME_HEVC : MIME_AVC;
        bitrate = hevc
                ? Math.max(800_000, (int) (h264Target * HEVC_BITRATE_RATIO))
                : h264Target;
        minFrameIntervalNs = 1_000_000_000L / Math.max(1, frameRate);
    }

    /** 车机是否有可用的 HEVC 硬编码器；结果缓存，失败只探测一次。 */
    private static boolean isHevcEncoderAvailable() {
        Boolean cached = sHevcEncoderAvailable;
        if (cached != null) return cached;
        boolean available = false;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    if (!MIME_HEVC.equalsIgnoreCase(type)) continue;
                    // 排除软件编码器，MT8666 上软编扛不住四路 1280x800。
                    String name = info.getName() == null ? "" : info.getName().toLowerCase();
                    if (name.contains("google") || name.contains("software")
                            || name.contains("c2.android")) continue;
                    available = true;
                    break;
                }
                if (available) break;
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "HEVC encoder probe failed: " + t.getMessage());
        }
        sHevcEncoderAvailable = available;
        AppLog.i(TAG, "HEVC encoder available=" + available);
        return available;
    }

    public void start(String timestamp) {
        if (running) return;
        running = true;
        thread = new HandlerThread("EvsRecorder-" + position,
                Process.THREAD_PRIORITY_FOREGROUND);
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> openSegment(timestamp));
    }

    /** 切换分段：关闭当前文件并用新的时间戳重新开一段。 */
    public void rotate(String timestamp) {
        Handler h = handler;
        if (h == null || !running) return;
        h.post(() -> {
            clearQueue();
            closeSegment();
            openSegment(timestamp);
        });
    }

    public void stop() {
        running = false;
        Handler h = handler;
        // 必须在清空字段前捕获局部引用，否则 post 执行时 thread 已经是 null，
        // HandlerThread 永远不会 quit（每停一次泄漏一个常驻线程）。
        final HandlerThread t = thread;
        if (h != null) {
            h.post(this::closeSegment);
            if (t != null) h.post(t::quitSafely);
        }
        handler = null;
        thread = null;
        clearQueue();
    }

    /**
     * 由 EvsRawClient 的读线程调用；共享帧池直接入队，不再拷贝。
     */
    public void pushFrame(EvsFrame frame) {
        if (!running || frame == null) return;
        // 共享帧池：队列直接持有 frame，不再拷贝 2MB。
        frame.retain();
        if (!queue.offer(frame)) {
            frame.release();
            droppedFrames++;
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastDropLogAt > 10000) {
                lastDropLogAt = now;
                AppLog.w(TAG, position + " queue full, dropped=" + droppedFrames);
            }
        }
    }

    private void clearQueue() {
        EvsFrame frame;
        while ((frame = queue.poll()) != null) {
            frame.release();
        }
    }

    private void openSegment(String timestamp) {
        openSegment(timestamp, true);
    }

    private void openSegment(String timestamp, boolean allowHevcFallback) {
        if (!running) return;
        try {
            // 用户可能在上个分段修改了画质，这里重新读取。
            applyQualityConfig();

            File dir = StorageHelper.getFinalVideoDir(context);
            if (dir == null || (!dir.exists() && !dir.mkdirs())) {
                AppLog.e(TAG, "no video dir");
                return;
            }
            // 先写 .mp4.tmp，close 时再改名。这样回放列表不会看到
            // 正在写入、没有 moov 的半成品 mp4。
            cleanupStaleTemp(dir);
            currentFile = new File(dir, timestamp + "_" + position + ".mp4.tmp");

            encoder = createEncoder(mime);
            colorFormat = chooseColorFormat(encoder.getCodecInfo(), mime, width, height);
            if (colorFormat < 0) {
                AppLog.e(TAG, "no supported YUV color format for " + mime);
                encoder.release();
                encoder = null;
                return;
            }

            MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec);
            // 实时录制提示：部分车机编码器会因此降低缓冲和延迟。
            try {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0); // realtime
            } catch (Throwable ignored) {
            }
            try {
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, 30);
            } catch (Throwable ignored) {
            }
            applyHighProfileIfSupported(encoder, format, mime);
            // 低光/运动下 VBR 容易把码率压得太低，优先用 CBR 保住画面细节。
            try {
                MediaCodecInfo.CodecCapabilities caps =
                        encoder.getCodecInfo().getCapabilitiesForType(mime);
                MediaCodecInfo.EncoderCapabilities ec = caps.getEncoderCapabilities();
                int cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
                if (ec != null && ec.isBitrateModeSupported(cbr)) {
                    format.setInteger(MediaFormat.KEY_BITRATE_MODE, cbr);
                }
            } catch (Throwable ignored) {
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(currentFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            trackIndex = -1;
            muxerStarted = false;
            segmentStartNs = System.nanoTime();
            lastPtsSlot = -1;
            firstPtsSlot = -1;

            AppLog.i(TAG, "segment open " + currentFile.getAbsolutePath()
                    + " codec=" + (MIME_HEVC.equals(mime) ? "HEVC" : "H.264")
                    + " fmt=" + colorFormat + " bitrate=" + bitrate
                    + " fps=" + frameRate + " gop=" + iFrameIntervalSec + "s");

            if (handler != null) {
                handler.post(this::encodeLoop);
            }
        } catch (Throwable t) {
            AppLog.e(TAG, "openSegment failed: " + t, t);
            closeSegment();
            // 有些车机的 HEVC 编码器只支持 Surface 输入，ByteBuffer(NV12)
            // 配置会失败。此时永久回退 H.264，保证录像不中断。
            if (allowHevcFallback && MIME_HEVC.equals(mime)) {
                AppLog.w(TAG, "HEVC segment failed, fallback to H.264");
                sHevcEncoderAvailable = false;
                openSegment(timestamp, false);
            }
        }
    }

    private void encodeLoop() {
        if (!running || encoder == null) return;
        try {
            drainEncoder(false);

            EvsFrame frame = queue.poll(20, TimeUnit.MILLISECONDS);
            if (frame != null) {
                try {
                    encodeFrame(frame);
                } finally {
                    frame.release();
                }
            }

            drainEncoder(false);
            if (handler != null) {
                handler.post(this::encodeLoop);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            AppLog.e(TAG, "encodeLoop failed: " + t, t);
            if (handler != null) handler.postDelayed(this::encodeLoop, 100);
        }
    }

    /**
     * 在编码器支持时启用更高效的 Profile：
     *   HEVC -> Main Profile / Level 4
     *   H.264 -> High Profile（CABAC）
     * 不支持则保持默认 profile，避免 configure 失败。
     */
    private void applyHighProfileIfSupported(MediaCodec encoder, MediaFormat format,
                                             String mimeType) {
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    encoder.getCodecInfo().getCapabilitiesForType(mimeType);
            if (MIME_HEVC.equals(mimeType)) {
                boolean main = false;
                boolean level4 = false;
                for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain) main = true;
                    if (pl.level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4) level4 = true;
                }
                if (main) {
                    format.setInteger(MediaFormat.KEY_PROFILE,
                            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
                    if (level4) {
                        format.setInteger(MediaFormat.KEY_LEVEL,
                                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4);
                    }
                    AppLog.i(TAG, "encoder profile=HEVC Main level4=" + level4);
                }
                return;
            }
            boolean high = false;
            boolean level41 = false;
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) high = true;
                if (pl.level >= MediaCodecInfo.CodecProfileLevel.AVCLevel41) level41 = true;
            }
            if (high) {
                format.setInteger(MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                if (level41) {
                    format.setInteger(MediaFormat.KEY_LEVEL,
                            MediaCodecInfo.CodecProfileLevel.AVCLevel41);
                }
                AppLog.i(TAG, "encoder profile=High level41=" + level41);
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "profile probe failed: " + t.getMessage());
        }
    }

    /**
     * 优先选硬件编码器。四路 1280x800 同时编码时，落回软编会直接拖垮车机。
     * 找不到明确的硬编时退回系统默认编码器，保证仍能录制。
     */
    private static MediaCodec createEncoder(String mimeType) throws IOException {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (!info.isEncoder()) continue;
                boolean supports = false;
                for (String type : info.getSupportedTypes()) {
                    if (mimeType.equalsIgnoreCase(type)) {
                        supports = true;
                        break;
                    }
                }
                if (!supports) continue;
                String name = info.getName() == null ? "" : info.getName().toLowerCase();
                if (name.contains("google") || name.contains("software")
                        || name.contains("c2.android")) continue;
                return MediaCodec.createByCodecName(info.getName());
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "hardware encoder pick failed: " + t.getMessage());
        }
        return MediaCodec.createEncoderByType(mimeType);
    }

    private void encodeFrame(EvsFrame frame) {
        if (encoder == null) return;

        // 固定帧率：把帧时间量化到 1/frameRate 的时间槽。
        // 10fps 时 PTS = 0, 100ms, 200ms...，不再受 99/101ms 输入抖动影响。
        long intervalNs = Math.max(1L, 1_000_000_000L / Math.max(1, frameRate));
        long elapsedNs = frame.timestampNs - segmentStartNs;
        if (elapsedNs < 0) elapsedNs = 0;
        long slot = Math.round((double) elapsedNs / intervalNs);
        if (firstPtsSlot < 0) firstPtsSlot = slot;
        if (slot <= lastPtsSlot) return; // 同一时间槽的重复帧直接丢
        lastPtsSlot = slot;

        int inputIndex;
        try {
            // 等最多 15ms 拿输入缓冲，避免 4 路编码时无缓冲直接丢帧。
            inputIndex = encoder.dequeueInputBuffer(15_000);
        } catch (Throwable t) {
            return;
        }
        if (inputIndex < 0) return;

        int size = convertToYuv(frame.data, frame.size);
        if (size <= 0) {
            encoder.queueInputBuffer(inputIndex, 0, 0, 0, 0);
            return;
        }

        ByteBuffer input = encoder.getInputBuffer(inputIndex);
        if (input == null) return;
        input.clear();
        input.put(nv12, 0, size);

        long ptsUs = (slot - firstPtsSlot)
                * (1_000_000L / Math.max(1, frameRate));
        encoder.queueInputBuffer(inputIndex, 0, size, ptsUs, 0);
    }

    private void drainEncoder(boolean endOfStream) {
        if (encoder == null) return;
        int guard = 0;
        while (guard++ < 64) {
            int outIndex;
            try {
                outIndex = encoder.dequeueOutputBuffer(bufferInfo, 0);
            } catch (Throwable t) {
                return;
            }
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxer != null && !muxerStarted) {
                    trackIndex = muxer.addTrack(encoder.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
                continue;
            }
            if (outIndex < 0) continue;

            ByteBuffer out = encoder.getOutputBuffer(outIndex);
            if (out != null && bufferInfo.size > 0) {
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    bufferInfo.size = 0;
                }
                if (bufferInfo.size > 0 && muxerStarted && trackIndex >= 0) {
                    out.position(bufferInfo.offset);
                    out.limit(bufferInfo.offset + bufferInfo.size);
                    muxer.writeSampleData(trackIndex, out, bufferInfo);
                }
            }
            encoder.releaseOutputBuffer(outIndex, false);
            if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                return;
            }
        }
    }

    private void closeSegment() {
        try {
            if (encoder != null) {
                // 不能再走 EOS 循环（ByteBuffer 输入没有 signalEndOfInputStream），
                // 只把当前可取的输出 drain 掉，然后 stop 让 muxer 写 moov。
                try {
                    drainEncoder(false);
                } catch (Throwable ignored) {
                }
                try {
                    encoder.stop();
                } catch (Throwable ignored) {
                }
                encoder.release();
            }
        } catch (Throwable ignored) {
        } finally {
            encoder = null;
        }

        try {
            if (muxer != null) {
                if (muxerStarted) {
                    try {
                        muxer.stop();
                    } catch (Throwable ignored) {
                    }
                }
                muxer.release();
            }
        } catch (Throwable ignored) {
        } finally {
            muxer = null;
            muxerStarted = false;
            trackIndex = -1;
        }

        if (currentFile != null) {
            if (currentFile.length() < MIN_VALID_FILE_SIZE) {
                currentFile.delete();
                AppLog.w(TAG, "drop empty segment " + currentFile.getName());
            } else {
                File dest = new File(currentFile.getParentFile(),
                        currentFile.getName().replace(".mp4.tmp", ".mp4"));
                if (dest.exists()) dest.delete();
                if (currentFile.renameTo(dest)) {
                    AppLog.i(TAG, "segment close " + dest.getAbsolutePath()
                            + " size=" + dest.length());
                } else {
                    AppLog.w(TAG, "segment rename failed " + currentFile.getName());
                }
            }
        }
        currentFile = null;
    }

    /** 清掉上次崩溃/断电留下的半成品 .mp4.tmp（超过 10 分钟）。 */
    private static void cleanupStaleTemp(File dir) {
        try {
            File[] files = dir.listFiles((d, name) -> name.endsWith(".mp4.tmp"));
            if (files == null) return;
            long now = System.currentTimeMillis();
            for (File f : files) {
                if (now - f.lastModified() > 10 * 60_000L) {
                    if (f.delete()) AppLog.w(TAG, "delete stale temp " + f.getName());
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * YUYV -> NV12 (semi-planar) 或 I420 (planar)。
     * 色度直接在偶数行采样，丢掉奇数行 UV，是标准 4:2:0 下采样。
     */
    private int convertToYuv(byte[] yuyv, int size) {
        int expected = width * height * 2;
        if (size < expected) return 0;

        int ySize = width * height;
        int uvSize = ySize / 4;
        boolean semiPlanar = colorFormat == COLOR_NV12;
        if (nv12.length < ySize + uvSize * 2) {
            nv12 = new byte[ySize + uvSize * 2];
        }

        // arm64 上走 NEON 原生转换；加载失败才回退 Java。
        if (EvsYuvNative.isAvailable()) {
            int n = EvsYuvNative.yuyvToNv12(
                    yuyv, size, nv12, width, height, semiPlanar);
            if (n > 0) return n;
        }

        int dstY = 0;
        int dstU = ySize;
        int dstV = ySize + uvSize;

        for (int y = 0; y < height; y += 2) {
            int row0 = y * width * 2;
            int row1 = row0 + width * 2;
            int pair = y / 2;

            for (int x = 0; x < width; x += 2) {
                int o = row0 + x * 2;
                nv12[dstY++] = yuyv[o];
                nv12[dstY++] = yuyv[o + 2];
            }
            if (y + 1 < height) {
                for (int x = 0; x < width; x += 2) {
                    int o = row1 + x * 2;
                    nv12[dstY++] = yuyv[o];
                    nv12[dstY++] = yuyv[o + 2];
                }
            }

            int uvRow = pair * (width / 2);
            for (int x = 0; x < width; x += 2) {
                int o = row0 + x * 2;
                int u = yuyv[o + 1] & 0xff;
                int v = yuyv[o + 3] & 0xff;
                int idx = uvRow + x / 2;
                if (semiPlanar) {
                    nv12[ySize + idx * 2] = (byte) u;
                    nv12[ySize + idx * 2 + 1] = (byte) v;
                } else {
                    nv12[dstU + idx] = (byte) u;
                    nv12[dstV + idx] = (byte) v;
                }
            }
        }
        return ySize + uvSize * 2;
    }

    private static int chooseColorFormat(MediaCodecInfo info, String mimeType,
                                         int width, int height) {
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    info.getCapabilitiesForType(mimeType);
            boolean hasNv12 = false;
            boolean hasI420 = false;
            for (int fmt : caps.colorFormats) {
                if (fmt == COLOR_NV12) hasNv12 = true;
                if (fmt == COLOR_I420) hasI420 = true;
            }
            if (hasNv12) return COLOR_NV12;
            if (hasI420) return COLOR_I420;
        } catch (Throwable ignored) {
        }
        return COLOR_NV12;
    }
}
