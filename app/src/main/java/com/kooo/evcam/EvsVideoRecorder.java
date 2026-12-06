package com.kooo.evcam;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 把 EVS 的一路 YUYV 原始帧编码成 MP4。
 *
 * 不依赖 Camera2，也不依赖 SurfaceTexture：
 *   YUYV -> NV12/I420 -> MediaCodec(H.264) -> MediaMuxer
 *
 * 分段、目录、命名由 {@link EvsRecordingManager} 统一控制，
 * 存储清理复用 EVCam 现有的 {@link StorageCleanupManager}。
 */
public class EvsVideoRecorder {

    private static final String TAG = "EvsVideoRecorder";

    private static final String MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    /**
     * HEVC 总开关（2026-11-28 决策，勿轻易回退）。
     * 实车验证发现车机 HEVC 硬编码器的帧间预测通路存在驱动级缺陷：
     * I 帧颜色正常，P/B 帧 UV 全画面饱和(≈250)致整幅发紫，回放与实时预览同现；
     * 且该编码器实测无视 GOP/CBR 目标并擅自插入 B 帧（29 秒仅 2 个 I 帧、
     * 均码率仅约 500kbps、帧率跌至 6.5fps）。
     * 供应商驱动修复前禁用 HEVC，探测逻辑原样保留，恢复时改回 true 即可。
     */
    private static final boolean HEVC_ENABLED = false;
    private static Boolean sHevcSupported;
    private String mime = MIME_AVC;
    private boolean hevc = false;
    private boolean codecFallbackTried = false;
    // 每路队列 6 帧吸收编码抖动；帧缓冲由共享 EvsFramePool 统一管理。
    private static final long MIN_VALID_FILE_SIZE = 1024;
    /**
     * 连续多少帧没能送进编码器就判定编码器卡死并重开分段。
     * 10fps 下约 5 秒：正常慢编码不会连续丢 50 帧，但驱动挂死足够确认。
     */
    private static final int STALL_FRAMES_TO_RESTART = 50;
    /** 编码器重开冷却：避免驱动持续损坏时每 5 秒建一个空分段。 */
    private static final long STALL_RESTART_COOLDOWN_MS = 30_000;

    private static final int COLOR_NV12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar; // 21
    private static final int COLOR_I420 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;     // 19

    // 画质参数在 applyQualityConfig() 中按设置刷新，下个分段生效。
    private int bitrate = 4_000_000;
    private int frameRate = 10;
    private int iFrameIntervalSec = 2;
    private long minFrameIntervalNs = 100_000_000L;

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
    /** 分段墙钟锚点：wallMs = segmentWallBaseMs + (frame.timestampNs - segmentMonoBaseNs)/1e6 */
    private long segmentWallBaseMs;
    private long segmentMonoBaseNs;
    /** 录像时间水印（机位+时间），按设置开关启用。 */
    private TimeWatermark watermark;
    private boolean watermarkEnabled;

    private final ArrayBlockingQueue<EvsFrame> queue = new ArrayBlockingQueue<>(6);
    private byte[] nv12;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private volatile long droppedFrames;
    private volatile long lastDropLogAt;
    /** 连续送不进编码器的帧数（只在编码线程读写）。 */
    private int encodeFailStreak = 0;
    private long lastStallRestartAt = 0;
    private long lastYuvMismatchLogAt = 0;
    private int colorFormat = COLOR_NV12;
    /** GPU 直送：四路都可用；单路失败时该路自动回退 CPU。 */
    private boolean gpuMode;
    private GpuYuyvEncoder gpuEncoder;
    private volatile boolean running;
    /** 固定 PTS：把每个编码帧量化到 1/frameRate 的时间槽，消除输入抖动。 */
    private long lastPtsSlot = -1;
    private long firstPtsSlot = -1;
    /** 新分段的 PTS 起点（编码器跨段复用时，输出 PTS 需要减去它）。 */
    private long segmentPtsBaseUs = 0;
    /** 已请求切换分段，等下一个关键帧再换 muxer。 */
    private String pendingRotateTimestamp = null;

    public EvsVideoRecorder(Context context, String position, int width, int height) {
        this.context = context.getApplicationContext();
        this.position = position;
        this.width = width;
        this.height = height;
        hevc = isHevcSupported();
        mime = hevc ? MIME_HEVC : MIME_AVC;
        watermark = new TimeWatermark(position);
        // 四路都走 GPU 直送，降低 CPU 的 YUYV→NV12 与拷贝开销；
        // 单路初始化/渲染失败会自动回退该路 CPU，不影响其它机位。
        gpuMode = new AppConfig(this.context).isGpuEncoderEnabled();
        applyQualityConfig();
        nv12 = new byte[width * height * 3 / 2];
        AppLog.i(TAG, "codec=" + (hevc ? "HEVC" : "AVC") + " position=" + position);
    }

    /**
     * 读取当前 EVS 画质设置（v113 保守模式，daemon 10fps）：
     *   标准：2Mbps/路，10fps，2 秒 I 帧
     *   清晰：4Mbps/路，10fps，2 秒 I 帧（默认）
     *   证据：6Mbps/路，10fps，1 秒 I 帧
     * 分段切换时会重新调用，设置改完下个分段生效。
     */
    private void applyQualityConfig() {
        int quality = new AppConfig(context).getEvsQuality();
        switch (quality) {
            case AppConfig.EVS_QUALITY_EVIDENCE:
                bitrate = 6_000_000;
                frameRate = 10;
                iFrameIntervalSec = 1;
                break;
            case AppConfig.EVS_QUALITY_CLEAR:
                bitrate = 4_000_000;
                frameRate = 10;
                // GOP 2s：减少关键帧开销，同码率下画面更稳。
                iFrameIntervalSec = 2;
                break;
            case AppConfig.EVS_QUALITY_STANDARD:
            default:
                bitrate = 2_000_000;
                frameRate = 10;
                iFrameIntervalSec = 2;
                break;
        }
        if (hevc) {
            // H.265 同画质约省 35%~45% 码率；这里按 62% 预算，留出兼容余量。
            bitrate = Math.max(500_000, (int) (bitrate * 0.62f));
        }
        minFrameIntervalNs = 1_000_000_000L / Math.max(1, frameRate);
        // 时间水印开关（与设置页「时间角标」同一个 key），下个分段生效
        watermarkEnabled = new AppConfig(context).isTimestampWatermarkEnabled();
    }

    /** 同时有 HEVC 编码器和解码器才启用，避免录完车机播不了。 */
    private static synchronized boolean isHevcSupported() {
        if (!HEVC_ENABLED) return false;
        if (sHevcSupported != null) return sHevcSupported;
        boolean encoder = false;
        boolean decoder = false;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                for (String type : info.getSupportedTypes()) {
                    if (!MIME_HEVC.equalsIgnoreCase(type)) continue;
                    if (info.isEncoder()) encoder = true;
                    else decoder = true;
                }
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "HEVC probe failed: " + t.getMessage());
        }
        sHevcSupported = encoder && decoder;
        return sHevcSupported;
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

    /** 切换分段：编码器已就绪时只换 muxer，等下一个关键帧落盘。 */
    public void rotate(String timestamp) {
        Handler h = handler;
        if (h == null || !running) return;
        h.post(() -> {
            clearQueue();
            if (encoder == null || muxer == null) {
                closeSegment();
                openSegment(timestamp);
                return;
            }
            pendingRotateTimestamp = timestamp;
            requestSyncFrame();
            AppLog.i(TAG, position + " segment rotate pending " + timestamp);
        });
    }

    private void requestSyncFrame() {
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(b);
        } catch (Throwable t) {
            AppLog.w(TAG, position + " request sync frame failed: " + t.getMessage());
        }
    }

    public void stop() {
        running = false;
        Handler h = handler;
        // 必须在清空字段前捕获局部引用，否则 post 执行时 thread 已经是 null，
        // HandlerThread 永远不会 quit（每停一次泄漏一个常驻线程）。
        final HandlerThread t = thread;
        if (h != null) {
            // 同步等待 closeSegment 完成：调用方紧接着可能开新段，
            // 旧 .tmp 必须在这里先封片，否则会留下孤儿文件。
            final java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(1);
            h.post(() -> {
                try {
                    closeSegment();
                } finally {
                    done.countDown();
                }
            });
            if (t != null) h.post(t::quitSafely);
            try {
                if (!done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    AppLog.w(TAG, position + " stop finalize timeout");
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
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
        if (!running) return;
        try {
            // 用户可能在上个分段修改了画质，这里重新读取。
            applyQualityConfig();

            File dir = new AppConfig(context).isUsingExternalSdCard()
                    ? EvsUsbRelay.getPendingDirectory(context)
                    : StorageHelper.getFinalVideoDir(context);
            if (dir == null || (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())) {
                AppLog.e(TAG, "no video dir");
                return;
            }
            // 先写 .mp4.tmp，close 时再改名。这样回放列表不会看到
            // 正在写入、没有 moov 的半成品 mp4。
            cleanupStaleTemp(dir);
            currentFile = new File(dir, timestamp + "_" + position + ".mp4.tmp");

            try {
                encoder = MediaCodec.createEncoderByType(mime);
            } catch (Throwable t) {
                if (hevc && !codecFallbackTried) {
                    AppLog.w(TAG, "HEVC encoder unavailable, fallback AVC: " + t.getMessage());
                    fallbackToAvc();
                    openSegment(timestamp);
                    return;
                }
                throw t;
            }
            if (gpuMode) {
                colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
            } else {
                colorFormat = chooseColorFormat(encoder.getCodecInfo(), width, height, mime);
                if (colorFormat < 0) {
                    AppLog.e(TAG, "no supported YUV color format for " + mime);
                    encoder.release();
                    encoder = null;
                    if (hevc && !codecFallbackTried) {
                        fallbackToAvc();
                        openSegment(timestamp);
                    }
                    return;
                }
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
                // 10fps 源不需要按 30fps 的 operating rate 驱动编码器，
                // 降低该 hint 可以减少编码器时钟/调度开销。
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, Math.max(1, frameRate));
            } catch (Throwable ignored) {
            }
            applyHighProfileIfSupported(encoder, format);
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
            android.view.Surface gpuSurface = gpuMode ? encoder.createInputSurface() : null;
            encoder.start();
            if (gpuMode) {
                gpuEncoder = new GpuYuyvEncoder(gpuSurface, width, height);
                AppLog.i(TAG, "GPU encoder ready position=" + position);
            }

            muxer = new MediaMuxer(currentFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            trackIndex = -1;
            muxerStarted = false;
            long monoNow = System.nanoTime();
            segmentStartNs = monoNow;
            segmentMonoBaseNs = monoNow;
            segmentWallBaseMs = System.currentTimeMillis();
            lastPtsSlot = -1;
            firstPtsSlot = -1;
            segmentPtsBaseUs = 0;
            pendingRotateTimestamp = null;

            AppLog.i(TAG, "segment open " + currentFile.getAbsolutePath()
                    + " codec=" + (hevc ? "HEVC" : "AVC")
                    + " fmt=" + colorFormat + " bitrate=" + bitrate
                    + " fps=" + frameRate + " gop=" + iFrameIntervalSec + "s");

            if (handler != null) {
                handler.post(this::encodeLoop);
            }
        } catch (Throwable t) {
            AppLog.e(TAG, "openSegment failed: " + t, t);
            closeSegment();
            if (gpuMode) {
                gpuMode = false;
                AppLog.w(TAG, position + " GPU encoder init failed, fallback to CPU");
                openSegment(timestamp);
                return;
            }
            if (hevc && !codecFallbackTried) {
                AppLog.w(TAG, "HEVC segment failed, fallback AVC and retry");
                fallbackToAvc();
                openSegment(timestamp);
            }
        }
    }

    private void encodeLoop() {
        if (!running || encoder == null) return;
        try {
            drainEncoder(false);

            EvsFrame frame = queue.poll(20, TimeUnit.MILLISECONDS);
            boolean encoded = false;
            if (frame != null) {
                try {
                    encoded = encodeFrame(frame);
                } finally {
                    frame.release();
                }
            }

            if (frame != null && !encoded) {
                if (++encodeFailStreak >= STALL_FRAMES_TO_RESTART) {
                    restartStalledSegment();
                    return;
                }
            } else {
                encodeFailStreak = 0;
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
     * 编码器连续丢帧（驱动挂死、4 路 HEVC 并发超限等）时重开分段。
     * 不重开的话会把一个没有画面的 mp4 一直写到下个分段，
     * 用户看到的就是“录了一小时，中间几段全是 0 帧”。
     */
    private void restartStalledSegment() {
        encodeFailStreak = 0;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastStallRestartAt < STALL_RESTART_COOLDOWN_MS) {
            // 重开过一次还是卡：继续丢帧等冷却，避免每 5 秒建一个空分段。
            return;
        }
        lastStallRestartAt = now;
        if (gpuMode) {
            gpuMode = false;
            AppLog.w(TAG, position + " GPU encoder stalled, fallback to CPU");
        }
        AppLog.w(TAG, position + " encoder stalled for "
                + STALL_FRAMES_TO_RESTART + " frames, restart segment");
        closeSegment();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
        openSegment(ts);
    }

    /**
     * 在编码器支持时启用 H.264 High Profile（CABAC），提升运动/低光压缩效率。
     * 不支持则保持默认 profile，避免 configure 失败。
     */
    private void applyHighProfileIfSupported(MediaCodec encoder, MediaFormat format) {
        if (hevc) return;
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    encoder.getCodecInfo().getCapabilitiesForType(mime);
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

    private void fallbackToAvc() {
        hevc = false;
        mime = MIME_AVC;
        codecFallbackTried = true;
        applyQualityConfig();
    }

    /**
     * @return true 表示这一帧已成功送进编码器；false 表示编码器暂时/持续不可用。
     *         同一时间槽的重复帧属于正常丢弃，按成功处理。
     */
    private boolean encodeFrame(EvsFrame frame) {
        if (encoder == null) return false;

        // 固定帧率：把帧时间量化到 1/frameRate 的时间槽。
        // 10fps 时 PTS = 0, 100ms, 200ms...，不再受 99/101ms 输入抖动影响。
        long intervalNs = Math.max(1L, 1_000_000_000L / Math.max(1, frameRate));
        long elapsedNs = frame.timestampNs - segmentStartNs;
        if (elapsedNs < 0) elapsedNs = 0;
        long slot = Math.round((double) elapsedNs / intervalNs);
        if (firstPtsSlot < 0) firstPtsSlot = slot;
        if (slot <= lastPtsSlot) return true; // 同一时间槽的重复帧直接丢
        lastPtsSlot = slot;

        long ptsUs = (slot - firstPtsSlot)
                * (1_000_000L / Math.max(1, frameRate));

        if (gpuMode) {
            GpuYuyvEncoder gpu = gpuEncoder;
            if (gpu == null) return false;
            TimeWatermark.Overlay overlay = null;
            if (watermarkEnabled && watermark != null) {
                long frameWallMs = segmentWallBaseMs
                        + (frame.timestampNs - segmentMonoBaseNs) / 1_000_000L;
                overlay = watermark.overlay(width, height, frameWallMs);
            }
            try {
                gpu.render(frame.data, ptsUs, overlay);
                return true;
            } catch (Throwable t) {
                AppLog.w(TAG, position + " GPU render failed: " + t.getMessage());
                return false;
            }
        }

        int inputIndex;
        try {
            // 等最多 15ms 拿输入缓冲，避免 4 路编码时无缓冲直接丢帧。
            inputIndex = encoder.dequeueInputBuffer(15_000);
        } catch (Throwable t) {
            return false;
        }
        if (inputIndex < 0) return false;

        ByteBuffer input;
        try {
            input = encoder.getInputBuffer(inputIndex);
        } catch (Throwable t) {
            input = null;
        }
        if (input == null) {
            try {
                encoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0);
            } catch (Throwable ignored) {
            }
            return false;
        }

        boolean semiPlanar = colorFormat == COLOR_NV12;
        boolean direct = false;
        int size = 0;
        if (EvsYuvNative.isAvailable() && input.isDirect()) {
            try {
                input.clear();
                size = EvsYuvNative.yuyvToNv12Direct(
                        frame.data, frame.size, input, width, height, semiPlanar);
                direct = size > 0;
            } catch (Throwable ignored) {
                direct = false;
            }
        }
        if (!direct) {
            size = convertToYuv(frame.data, frame.size);
            if (size <= 0) {
                // daemon 分辨率变了、帧被截断等：这帧写不进去，但必须把 input buffer
                // 用正确的 pts 还回去，否则编码器会一直卡在“没有可用输入缓冲”。
                try {
                    encoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0);
                } catch (Throwable ignored) {
                }
                return false;
            }
        }

        // 时间水印：机位 + 时间，叠加在 Y 平面（失败静默跳过，不影响录制）
        if (watermarkEnabled && watermark != null) {
            long frameWallMs = segmentWallBaseMs
                    + (frame.timestampNs - segmentMonoBaseNs) / 1_000_000L;
            if (direct) {
                watermark.draw(input, width, height, frameWallMs);
            } else {
                watermark.draw(nv12, width, height, frameWallMs);
            }
        }

        try {
            if (!direct) {
                input.clear();
                input.put(nv12, 0, size);
            }
            encoder.queueInputBuffer(inputIndex, 0, size, ptsUs, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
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
                boolean keyFrame = (bufferInfo.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (pendingRotateTimestamp != null && keyFrame) {
                    switchMuxerAtKeyFrame(pendingRotateTimestamp,
                            bufferInfo.presentationTimeUs);
                    pendingRotateTimestamp = null;
                }
                if (bufferInfo.size > 0 && muxerStarted && trackIndex >= 0) {
                    long relativePts = bufferInfo.presentationTimeUs - segmentPtsBaseUs;
                    if (relativePts < 0) relativePts = 0;
                    bufferInfo.presentationTimeUs = relativePts;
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

    /** 编码器不重建，在关键帧处关闭旧 muxer、打开新文件。 */
    private void switchMuxerAtKeyFrame(String timestamp, long keyPtsUs) {
        File oldFile = currentFile;
        boolean oldStarted = muxerStarted;
        try {
            if (muxer != null) {
                try {
                    if (oldStarted) muxer.stop();
                } finally {
                    muxer.release();
                }
            }
        } catch (Throwable t) {
            AppLog.w(TAG, position + " old muxer stop failed: " + t.getMessage());
        } finally {
            muxer = null;
            muxerStarted = false;
            trackIndex = -1;
        }
        if (oldFile != null && oldFile.length() >= MIN_VALID_FILE_SIZE && oldStarted) {
            File dest = new File(oldFile.getParentFile(),
                    oldFile.getName().replace(".mp4.tmp", ".mp4"));
            if (!dest.exists() && oldFile.renameTo(dest)) {
                AppLog.i(TAG, "segment close " + dest.getAbsolutePath()
                        + " size=" + dest.length());
            }
        } else if (oldFile != null) {
            oldFile.delete();
        }
        currentFile = null;
        segmentPtsBaseUs = keyPtsUs;
        try {
            File dir = new AppConfig(context).isUsingExternalSdCard()
                    ? EvsUsbRelay.getPendingDirectory(context)
                    : StorageHelper.getFinalVideoDir(context);
            File newFile = new File(dir, timestamp + "_" + position + ".mp4.tmp");
            MediaMuxer newMuxer = new MediaMuxer(newFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int newTrack = newMuxer.addTrack(encoder.getOutputFormat());
            newMuxer.start();
            muxer = newMuxer;
            trackIndex = newTrack;
            muxerStarted = true;
            currentFile = newFile;
            AppLog.i(TAG, "segment rotate at keyframe " + newFile.getAbsolutePath());
        } catch (Throwable t) {
            AppLog.e(TAG, position + " rotate muxer failed", t);
            pendingRotateTimestamp = null;
        }
    }

    private void closeSegment() {
        try {
            if (encoder != null) {
                if (gpuMode) {
                    try {
                        encoder.signalEndOfInputStream();
                        for (int i = 0; i < 20; i++) {
                            drainEncoder(true);
                            Thread.sleep(10);
                        }
                    } catch (Throwable ignored) {
                    }
                } else {
                    // ByteBuffer 输入没有 signalEndOfInputStream，只 drain 当前输出。
                    try {
                        drainEncoder(false);
                    } catch (Throwable ignored) {
                    }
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
            if (gpuEncoder != null) {
                gpuEncoder.release();
                gpuEncoder = null;
            }
        }

        boolean finalized = false;
        try {
            if (muxer != null) {
                MediaMuxer closingMuxer = muxer;
                try {
                    if (muxerStarted) {
                        closingMuxer.stop();
                        finalized = true;
                    }
                } finally {
                    closingMuxer.release();
                }
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "segment finalize failed: " + t.getMessage());
        } finally {
            muxer = null;
            muxerStarted = false;
            trackIndex = -1;
        }

        if (currentFile != null) {
            if (currentFile.length() < MIN_VALID_FILE_SIZE) {
                currentFile.delete();
                AppLog.w(TAG, "drop empty segment " + currentFile.getName());
            } else if (finalized) {
                File dest = new File(currentFile.getParentFile(),
                        currentFile.getName().replace(".mp4.tmp", ".mp4"));
                if (!dest.exists() && currentFile.renameTo(dest)) {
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
                    moveToRecovered(f);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 服务启动时清理上一次进程遗留的 .tmp。
     * 进程被杀后 muxer 无法再 stop()，这些文件已经无法正常封片，
     * 统一移到 Recovered/，避免污染回看列表和长期占用空间。
     */
    public static void cleanupOrphanedTemps(Context context, long olderThanMs) {
        try {
            File dir = new AppConfig(context).isUsingExternalSdCard()
                    ? EvsUsbRelay.getPendingDirectory(context)
                    : StorageHelper.getFinalVideoDir(context);
            if (dir == null) return;
            File[] files = dir.listFiles((d, name) -> name.endsWith(".mp4.tmp"));
            if (files == null) return;
            long now = System.currentTimeMillis();
            for (File f : files) {
                if (now - f.lastModified() > olderThanMs) {
                    moveToRecovered(f);
                }
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "cleanup orphan temp failed: " + t.getMessage());
        }
    }

    /** 把无法封片的 .tmp 移到 Recovered/，保留现场但不影响回看。 */
    private static void moveToRecovered(File file) {
        try {
            if (file.length() < MIN_VALID_FILE_SIZE) {
                if (file.delete()) AppLog.w(TAG, "drop tiny temp " + file.getName());
                return;
            }
            File dir = new File(file.getParentFile(), "Recovered");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                AppLog.w(TAG, "recovered dir create failed: " + dir);
                return;
            }
            File dest = new File(dir, file.getName());
            if (dest.exists()) {
                dest = new File(dir, file.getName() + "." + System.currentTimeMillis());
            }
            if (file.renameTo(dest)) {
                AppLog.w(TAG, "moved orphan temp to " + dest.getAbsolutePath());
            }
        } catch (Throwable t) {
            AppLog.w(TAG, "move orphan temp failed: " + t.getMessage());
        }
    }

    /**
     * YUYV -> NV12 (semi-planar) 或 I420 (planar)。
     * 色度直接在偶数行采样，丢掉奇数行 UV，是标准 4:2:0 下采样。
     */
    private int convertToYuv(byte[] yuyv, int size) {
        int expected = width * height * 2;
        if (size < expected) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastYuvMismatchLogAt > 10_000) {
                lastYuvMismatchLogAt = now;
                AppLog.w(TAG, position + " frame size mismatch: size=" + size
                        + " expected=" + expected + " (daemon resolution changed?)");
            }
            return 0;
        }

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

    private static int chooseColorFormat(MediaCodecInfo info, int width, int height,
                                         String mime) {
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    info.getCapabilitiesForType(mime);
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
