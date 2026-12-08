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
    private int bitrate = 3_000_000;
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
    private File outputDirectory;
    private int writtenSamples;
    private volatile boolean recording;
    private long segmentStartNs;
    /** 分段开始时的墙钟时间，用于把帧的 monotonic 时间换算成录制时间。 */
    private long segmentWallStartMs;

    private final ArrayBlockingQueue<EvsFrame> queue = new ArrayBlockingQueue<>(6);
    private byte[] nv12;
    /** 右上角时间角标；关闭时间角标时为 null。 */
    private EvsTimestampOverlay timestampOverlay;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private volatile long droppedFrames;
    private volatile long lastDropLogAt;
    /** 连续送不进编码器的帧数（只在编码线程读写）。 */
    private int encodeFailStreak = 0;
    private long lastStallRestartAt = 0;
    private long lastYuvMismatchLogAt = 0;
    private int colorFormat = COLOR_NV12;
    private volatile boolean running;
    private boolean segmentWriteFailed;
    private boolean restartRequested;
    /** 固定 PTS：把每个编码帧量化到 1/frameRate 的时间槽，消除输入抖动。 */
    private long lastPtsSlot = -1;
    private long firstPtsSlot = -1;

    public EvsVideoRecorder(Context context, String position, int width, int height) {
        this.context = context.getApplicationContext();
        this.position = position;
        this.width = width;
        this.height = height;
        hevc = isHevcSupported();
        mime = hevc ? MIME_HEVC : MIME_AVC;
        nv12 = new byte[width * height * 3 / 2];
        if (new AppConfig(context).isTimestampWatermarkEnabled()) {
            timestampOverlay = new EvsTimestampOverlay(width, height);
        }
        AppLog.i(TAG, "codec=" + (hevc ? "HEVC" : "AVC") + " position=" + position
                + " timestampOverlay=" + (timestampOverlay != null));
    }

    /**
     * 读取当前 EVS 画质设置（v113 保守模式，daemon 10fps）：
     *   标准：2Mbps/路，10fps，2 秒 I 帧
     *   清晰：3Mbps/路，10fps，2 秒 I 帧（默认）
     *   证据：6Mbps/路，10fps，1 秒 I 帧
     * 分段切换时会重新调用，设置改完下个分段生效。
     */
    static int bitrateForQuality(int quality) {
        switch (quality) {
            case AppConfig.EVS_QUALITY_EVIDENCE: return 6_000_000;
            case AppConfig.EVS_QUALITY_CLEAR: return 3_000_000;
            default: return 2_000_000;
        }
    }

    private void applyQualityConfig(int quality) {
        bitrate = bitrateForQuality(quality);
        frameRate = 10;
        switch (quality) {
            case AppConfig.EVS_QUALITY_EVIDENCE:
                iFrameIntervalSec = 1;
                break;
            case AppConfig.EVS_QUALITY_CLEAR:
                // GOP 2s：减少关键帧开销，同码率下画面更稳。
                iFrameIntervalSec = 2;
                break;
            case AppConfig.EVS_QUALITY_STANDARD:
            default:
                iFrameIntervalSec = 2;
                break;
        }
        if (hevc) {
            // H.265 同画质约省 35%~45% 码率；这里按 62% 预算，留出兼容余量。
            bitrate = Math.max(500_000, (int) (bitrate * 0.62f));
        }
        minFrameIntervalNs = 1_000_000_000L / Math.max(1, frameRate);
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

    synchronized void start() {
        if (running) return;
        running = true;
        thread = new HandlerThread("EvsRecorder-" + position,
                Process.THREAD_PRIORITY_FOREGROUND);
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    synchronized void beginSegment(String timestamp, File directory, int quality,
                                   long durationMs, int version) {
        handler.post(() -> {
            if (currentFile != null) {
                handler.removeCallbacks(encodeTask);
                closeSegment();
                clearQueue();
            }
            segmentVersion = version;
            openSegment(timestamp, directory, quality, durationMs, version);
        });
    }

    void finishSegment(Runnable completion) {
        Handler h = handler;
        if (h == null || !running) {
            completion.run();
            return;
        }
        boolean posted = h.post(() -> {
            try {
                h.removeCallbacks(encodeTask);
                closeSegment();
            } finally {
                clearQueue();
                completion.run();
            }
        });
        if (!posted) completion.run();
    }

    boolean isRecording() {
        return recording;
    }

    public synchronized void stop() {
        running = false;
        Handler h = handler;
        // 必须在清空字段前捕获局部引用，否则 post 执行时 thread 已经是 null，
        // HandlerThread 永远不会 quit（每停一次泄漏一个常驻线程）。
        final HandlerThread t = thread;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            h.post(() -> {
                try {
                    closeSegment();
                } finally {
                    clearQueue();
                    if (t != null) t.quitSafely();
                }
            });
        }
    }

    /**
     * 由 EvsRawClient 的读线程调用；共享帧池直接入队，不再拷贝。
     */
    public synchronized void pushFrame(EvsFrame frame) {
        if (!running || !recording || frame == null) return;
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

    private synchronized void clearQueue() {
        EvsFrame frame;
        while ((frame = queue.poll()) != null) {
            frame.release();
        }
    }

    private final Runnable encodeTask = this::encodeLoop;
    private int segmentQuality;
    private long segmentDurationMs;
    private int segmentVersion;

    private void openSegment(String timestamp, File dir, int quality, long durationMs, int version) {
        if (!running || version != segmentVersion) return;
        try {
            // 用户可能在上个分段修改了画质，这里重新读取。
            segmentQuality = quality;
            segmentDurationMs = durationMs;
            restartRequested = false;
            applyQualityConfig(quality);
            // 时间角标开关允许在下个分段生效。
            if (new AppConfig(context).isTimestampWatermarkEnabled()) {
                if (timestampOverlay == null) {
                    timestampOverlay = new EvsTimestampOverlay(width, height);
                }
            } else {
                timestampOverlay = null;
            }

            outputDirectory = dir;
            long estimatedBytes = (long) bitrate * segmentDurationMs / 8_000L;
            AppLog.i(TAG, "segment estimate position=" + position
                    + " durationMs=" + segmentDurationMs
                    + " perCamera=" + StorageHelper.formatSize(estimatedBytes)
                    + " fourCamera=" + StorageHelper.formatSize(estimatedBytes * 4));
            // 先写 .mp4.tmp，close 时再改名。这样回放列表不会看到
            // 正在写入、没有 moov 的半成品 mp4。
            currentFile = StorageCleanupManager.reserveVideoFile(dir, timestamp, position);
            segmentWriteFailed = false;
            writtenSamples = 0;

            try {
                encoder = MediaCodec.createEncoderByType(mime);
            } catch (Throwable t) {
                if (hevc && !codecFallbackTried) {
                    AppLog.w(TAG, "HEVC encoder unavailable, fallback AVC: " + t.getMessage());
                    closeSegment();
                    fallbackToAvc();
                    openSegment(timestamp, dir, quality, durationMs, version);
                    return;
                }
                throw t;
            }
            colorFormat = chooseColorFormat(encoder.getCodecInfo(), width, height, mime);
            if (colorFormat < 0) {
                AppLog.e(TAG, "no supported YUV color format for " + mime);
                closeSegment();
                if (hevc && !codecFallbackTried) {
                    fallbackToAvc();
                    openSegment(timestamp, dir, quality, durationMs, version);
                }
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
            encoder.start();

            muxer = new MediaMuxer(currentFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            trackIndex = -1;
            muxerStarted = false;
            segmentStartNs = System.nanoTime();
            segmentWallStartMs = System.currentTimeMillis();
            lastPtsSlot = -1;
            firstPtsSlot = -1;
            recording = true;

            AppLog.i(TAG, "segment open " + currentFile.getAbsolutePath()
                    + " codec=" + (hevc ? "HEVC" : "AVC")
                    + " fmt=" + colorFormat + " bitrate=" + bitrate
                    + " fps=" + frameRate + " gop=" + iFrameIntervalSec + "s");

            if (handler != null) {
                handler.post(encodeTask);
            }
        } catch (Throwable t) {
            AppLog.e(TAG, "openSegment failed: " + t, t);
            closeSegment();
            if (hevc && !codecFallbackTried) {
                AppLog.w(TAG, "HEVC segment failed, fallback AVC and retry");
                fallbackToAvc();
                openSegment(timestamp, dir, quality, durationMs, version);
            }
        }
    }

    private void encodeLoop() {
        if (!running || encoder == null) return;
        if (segmentWriteFailed || restartRequested) return;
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
                handler.post(encodeTask);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            AppLog.e(TAG, "encodeLoop failed: " + t, t);
            if (segmentWriteFailed) {
                if (!restartRequested) requestStopAfterWriteFailure();
                return;
            }
            if (handler != null) handler.postDelayed(encodeTask, 100);
        }
    }

    private void requestStopAfterWriteFailure() {
        restartRequested = true;
        Handler currentHandler = handler;
        if (currentHandler != null) currentHandler.removeCallbacks(encodeTask);
        if (currentHandler != null) currentHandler.post(() -> {
            closeSegment();
            clearQueue();
        });
    }

    /**
     * 编码器连续丢帧（驱动挂死、4 路 HEVC 并发超限等）时重开分段。
     * 不重开的话会把一个没有画面的 mp4 一直写到下个分段，
     * 用户看到的就是“录了一小时，中间几段全是 0 帧”。
     */
    private void restartStalledSegment() {
        encodeFailStreak = 0;
        if (segmentWriteFailed || restartRequested) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastStallRestartAt < STALL_RESTART_COOLDOWN_MS) {
            // 重开过一次还是卡：继续丢帧等冷却，避免每 5 秒建一个空分段。
            handler.post(encodeTask);
            return;
        }
        lastStallRestartAt = now;
        AppLog.w(TAG, position + " encoder stalled for "
                + STALL_FRAMES_TO_RESTART + " frames, restart segment");
        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
        int version = segmentVersion;
        File directory = outputDirectory;
        int quality = segmentQuality;
        long durationMs = segmentDurationMs;
        closeSegment();
        if (handler != null && running && directory != null) {
            openSegment(timestamp, directory, quality, durationMs, version);
        }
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

        int inputIndex;
        try {
            // 等最多 15ms 拿输入缓冲，避免 4 路编码时无缓冲直接丢帧。
            inputIndex = encoder.dequeueInputBuffer(15_000);
        } catch (Throwable t) {
            return false;
        }
        if (inputIndex < 0) return false;

        int size = convertToYuv(frame.data, frame.size);
        if (size <= 0) {
            // daemon 分辨率变了、帧被截断等：这帧写不进去，但必须把 input buffer
            // 用正确的 pts 还回去，否则编码器会一直卡在“没有可用输入缓冲”。
            try {
                encoder.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0);
            } catch (Throwable ignored) {
            }
            return false;
        }

        if (timestampOverlay != null) {
            // 角标只改 Y 平面。优先用帧的采集时间，而不是编码线程当前时间：
            // frame.timestampNs 与 segmentStartNs 都来自 CLOCK_MONOTONIC，
            // 队列延迟不会再让角标比画面晚 1 秒。
            long wallMs = System.currentTimeMillis();
            if (frame.timestampNs > 0 && segmentWallStartMs > 0) {
                long deltaMs = (frame.timestampNs - segmentStartNs) / 1_000_000L;
                if (deltaMs < 0) deltaMs = 0;
                long candidate = segmentWallStartMs + deltaMs;
                // 采集时间不应超过当前时间太多；异常时回退到墙钟。
                if (candidate <= System.currentTimeMillis() + 2000L) {
                    wallMs = candidate;
                }
            }
            timestampOverlay.draw(nv12, wallMs);
        }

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

        try {
            input.clear();
            input.put(nv12, 0, size);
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
                    try {
                        trackIndex = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    } catch (RuntimeException e) {
                        segmentWriteFailed = true;
                        throw e;
                    }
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
                    try {
                        muxer.writeSampleData(trackIndex, out, bufferInfo);
                        writtenSamples++;
                    } catch (RuntimeException t) {
                        segmentWriteFailed = true;
                        AppLog.e(TAG, position + " muxer write failed; closing segment", t);
                        encoder.releaseOutputBuffer(outIndex, false);
                        throw t;
                    }
                }
            }
            encoder.releaseOutputBuffer(outIndex, false);
            if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                return;
            }
        }
    }

    private void closeSegment() {
        recording = false;
        boolean muxerFinalized = false;
        try {
            if (encoder != null) {
                // 不能再走 EOS 循环（ByteBuffer 输入没有 signalEndOfInputStream），
                // 只把当前可取的输出 drain 掉，然后 stop 让 muxer 写 moov。
                try {
                    if (!segmentWriteFailed) drainEncoder(false);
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
                        muxerFinalized = true;
                    } catch (Throwable failure) {
                        AppLog.e(TAG, position + " muxer stop failed", failure);
                    }
                } else {
                    AppLog.w(TAG, position + " muxer never started; segment will be quarantined");
                }
                try {
                    muxer.release();
                } catch (Throwable failure) {
                    muxerFinalized = false;
                    AppLog.e(TAG, position + " muxer release failed", failure);
                }
            }
        } catch (Throwable failure) {
            muxerFinalized = false;
            AppLog.e(TAG, position + " muxer release failed", failure);
        } finally {
            muxer = null;
            muxerStarted = false;
            trackIndex = -1;
        }

        if (currentFile != null) {
            File finishedFile = currentFile;
            File dest = StorageCleanupManager.finishVideoFile(finishedFile,
                    muxerFinalized && !segmentWriteFailed && writtenSamples > 0
                            && finishedFile.length() >= MIN_VALID_FILE_SIZE);
            if (dest != null) {
                long durationMs = segmentWallStartMs > 0
                        ? Math.max(0, System.currentTimeMillis() - segmentWallStartMs) : 0;
                long averageBitrate = durationMs > 0
                        ? dest.length() * 8_000L / durationMs : 0;
                AppLog.i(TAG, "segment close " + dest.getAbsolutePath()
                        + " size=" + dest.length()
                        + " durationMs=" + durationMs
                        + " avgBitrate=" + averageBitrate);
            } else {
                AppLog.w(TAG, "segment not published; retaining temp file "
                        + finishedFile.getAbsolutePath());
            }
        }
        currentFile = null;
        outputDirectory = null;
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
