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
import android.os.SystemClock;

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
 * 编码优先 H.265（HEVC），不支持时自动回退 H.264。
 * HEVC 同画质约用 AVC 70% 码率，文件更小；画质档位仍由 AppConfig 控制。
 *
 * 分段、目录、命名由 {@link EvsRecordingManager} 统一控制，
 * 存储清理复用 EVCam 现有的 {@link StorageCleanupManager}。
 */
public class EvsVideoRecorder {

    private static final String TAG = "EvsVideoRecorder";

    private static final String MIME_AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String MIME_HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC;
    /** HEVC 同画质约需 AVC 的 70% 码率；不支持 HEVC 时回退 AVC 原码率。 */
    private static final float HEVC_BITRATE_SCALE = 0.70f;
    private static final String PREF_ENCODER = "evs_encoder";
    private static final String KEY_HEVC_DISABLED = "hevc_disabled";
    // 每路队列 6 帧吸收编码抖动；帧缓冲由共享 EvsFramePool 统一管理。
    private static final long MIN_VALID_FILE_SIZE = 1024;

    private static final int COLOR_NV12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar; // 21
    private static final int COLOR_I420 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;     // 19

    // 画质参数在 applyQualityConfig() 中按设置刷新，下个分段生效。
    private int bitrate = 2_500_000;
    private int effectiveBitrate = 2_500_000;
    private String mime = MIME_AVC;
    private String bitrateMode = "default";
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
    private String currentTimestamp;
    private long segmentOpenAtMs;
    private int receivedFrames;
    /** HEVC 运行时资源不足时置位，后续分段直接用 AVC，避免重复失败。 */
    private boolean forceAvc;

    private final ArrayBlockingQueue<EvsFrame> queue = new ArrayBlockingQueue<>(6);
    private byte[] nv12;
    private EvsTimestampWatermark timestampWatermark;
    private boolean timestampWatermarkEnabled;
    /** 本分段是否写在中转缓存目录（回到 U 盘需要交给 FileTransferManager）。 */
    private volatile boolean relayMode;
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
        // 23 款 VF11 的 MTK HEVC 编码器不支持 4 路并发，默认直接用 AVC；
        // 其它车型仍 HEVC 优先，运行期失败会回退并持久化 hevc_disabled。
        forceAvc = AppConfig.isAvmHookDevice()
                || this.context.getSharedPreferences(PREF_ENCODER, Context.MODE_PRIVATE)
                        .getBoolean(KEY_HEVC_DISABLED, false);
        applyQualityConfig();
        nv12 = new byte[width * height * 3 / 2];
    }

    /**
     * 读取当前 EVS 画质设置（v113 保守模式，daemon 10fps）。
     *
     * <p>省存储策略（2026-12-08）：23 款只能走 AVC，且大量时间是停车/低速的静止画面。
     * 用 VBR 而不是固定码率，静止时码率会自动降到很低；下面的数值是<b>上限</b>。
     * <pre>
     *   标准：1.5Mbps 上限，10fps，2 秒 I 帧  —— 日常够看，最省空间
     *   清晰：2.5Mbps 上限，10fps，2 秒 I 帧  —— 默认，平衡画质与体积
     *   证据：4Mbps  上限，10fps，1 秒 I 帧  —— 要看清车牌/细节时用
     * </pre>
     * 相比原来 4/6Mbps 的固定码率，静止画面上限不再被占满，实际体积可降一半以上。
     * 分段切换时会重新调用，设置改完下个分段生效。
     */
    private void applyQualityConfig() {
        AppConfig config = new AppConfig(context);
        int quality = config.getEvsQuality();
        timestampWatermarkEnabled = config.isTimestampWatermarkEnabled();
        switch (quality) {
            case AppConfig.EVS_QUALITY_EVIDENCE:
                bitrate = 4_000_000;
                frameRate = 10;
                iFrameIntervalSec = 1;
                break;
            case AppConfig.EVS_QUALITY_CLEAR:
                bitrate = 2_500_000;
                frameRate = 10;
                // GOP 2s：减少关键帧开销，同码率下画面更稳。
                iFrameIntervalSec = 2;
                break;
            case AppConfig.EVS_QUALITY_STANDARD:
            default:
                bitrate = 1_500_000;
                frameRate = 10;
                iFrameIntervalSec = 2;
                break;
        }
        minFrameIntervalNs = 1_000_000_000L / Math.max(1, frameRate);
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
        if (!running) return;
        try {
            // 用户可能在上个分段修改了画质，这里重新读取。
            applyQualityConfig();
            if (timestampWatermarkEnabled && timestampWatermark == null) {
                timestampWatermark = new EvsTimestampWatermark(width, height);
            }

            // 中转写入开启时先写内部缓存，分段结束后再由 FileTransferManager
            // 搬到 U 盘（带空间保护、原子改名），避免U盘慢速导致丢帧。
            relayMode = relayEnabled();
            File dir = relayMode ? relayDir() : StorageHelper.getFinalVideoDir(context);
            if (dir == null || (!dir.exists() && !dir.mkdirs())) {
                AppLog.e(TAG, "no video dir");
                return;
            }
            // 先写 .mp4.tmp，close 时再改名。这样回放列表不会看到
            // 正在写入、没有 moov 的半成品 mp4。
            cleanupStaleTemp(dir);
            currentFile = new File(dir, timestamp + "_" + position + ".mp4.tmp");
            currentTimestamp = timestamp;
            segmentOpenAtMs = SystemClock.uptimeMillis();
            receivedFrames = 0;

            if (!createEncoder()) {
                AppLog.e(TAG, "no usable AVC/HEVC encoder");
                return;
            }

            muxer = new MediaMuxer(currentFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            trackIndex = -1;
            muxerStarted = false;
            segmentStartNs = System.nanoTime();
            lastPtsSlot = -1;
            firstPtsSlot = -1;

            AppLog.i(TAG, "segment open " + currentFile.getAbsolutePath()
                    + " fmt=" + colorFormat + " codec=" + mime
                    + " bitrate=" + effectiveBitrate
                    + " fps=" + frameRate + " gop=" + iFrameIntervalSec + "s" + " mode=" + bitrateMode
                    + " timestampWatermark=" + timestampWatermarkEnabled);

            if (handler != null) {
                handler.post(this::encodeLoop);
            }
        } catch (Throwable t) {
            AppLog.e(TAG, "openSegment failed: " + t, t);
            closeSegment();
        }
    }

    private void encodeLoop() {
        if (!running || encoder == null) return;
        // HEVC 在本车 4 路并发时可能报资源不足（0x80001005）且无输出。
        // 3 秒内没有输出格式/关键帧就自动切 AVC，保证录制不中断。
        if (!forceAvc && muxer != null && !muxerStarted
                && SystemClock.uptimeMillis() - segmentOpenAtMs > 3000
                && receivedFrames >= 10) {
            AppLog.w(TAG, "HEVC no output in 3s, fallback to AVC: " + position);
            forceAvc = true;
            context.getSharedPreferences(PREF_ENCODER, Context.MODE_PRIVATE)
                    .edit().putBoolean(KEY_HEVC_DISABLED, true).apply();
            String ts = currentTimestamp;
            closeSegment();
            if (running && ts != null) {
                openSegment(ts);
            }
            return;
        }
        try {
            drainEncoder(false);

            EvsFrame frame = queue.poll(20, TimeUnit.MILLISECONDS);
            if (frame != null) {
                receivedFrames++;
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
     * HEVC 优先、AVC 回退；设置码率/帧率/GOP/CBR/profile 并启动编码器。
     * HEVC 码率取 AVC 预设的 70%，在相近画质下减小文件。
     */
    private boolean createEncoder() {
        String[] candidates = forceAvc
                ? new String[]{MIME_AVC}
                : new String[]{MIME_HEVC, MIME_AVC};
        for (String candidate : candidates) {
            MediaCodec enc = null;
            try {
                enc = MediaCodec.createEncoderByType(candidate);
                int fmt = chooseColorFormat(enc.getCodecInfo(), width, height, candidate);
                if (fmt < 0) {
                    AppLog.w(TAG, "no supported YUV color format for " + candidate);
                    enc.release();
                    continue;
                }
                int target = MIME_HEVC.equals(candidate)
                        ? Math.max(500_000, (int) (bitrate * HEVC_BITRATE_SCALE))
                        : bitrate;
                MediaFormat format = MediaFormat.createVideoFormat(candidate, width, height);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, fmt);
                format.setInteger(MediaFormat.KEY_BIT_RATE, target);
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
                applyCodecProfileIfSupported(enc, format, candidate);
                // 省存储：优先用 VBR，静止/低速画面码率会自动降到很低，
                // 长时间停车监控能省一半以上空间。CBR 会把上限固定占满，只作兜底。
                try {
                    MediaCodecInfo.CodecCapabilities caps =
                            enc.getCodecInfo().getCapabilitiesForType(candidate);
                    MediaCodecInfo.EncoderCapabilities ec = caps.getEncoderCapabilities();
                    if (ec != null) {
                        int vbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR;
                        int cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR;
                        if (ec.isBitrateModeSupported(vbr)) {
                            format.setInteger(MediaFormat.KEY_BITRATE_MODE, vbr);
                            bitrateMode = "VBR";
                            AppLog.i(TAG, "bitrate mode=VBR (upper bound " + target + ")");
                        } else if (ec.isBitrateModeSupported(cbr)) {
                            format.setInteger(MediaFormat.KEY_BITRATE_MODE, cbr);
                            bitrateMode = "CBR";
                            AppLog.i(TAG, "bitrate mode=CBR (VBR unsupported)");
                        }
                    }
                } catch (Throwable ignored) {
                }
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
                encoder = enc;
                mime = candidate;
                colorFormat = fmt;
                effectiveBitrate = target;
                AppLog.i(TAG, "encoder " + candidate + " bitrate=" + target
                        + " (preset=" + bitrate + ")");
                return true;
            } catch (Throwable t) {
                AppLog.w(TAG, "encoder " + candidate + " unavailable: " + t.getMessage());
                if (enc != null) {
                    try {
                        enc.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return false;
    }

    /**
     * HEVC 用 Main profile；AVC 用 High profile。不支持则保持默认，避免 configure 失败。
     */
    private void applyCodecProfileIfSupported(MediaCodec encoder, MediaFormat format,
                                              String mimeType) {
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    encoder.getCodecInfo().getCapabilitiesForType(mimeType);
            if (MIME_HEVC.equals(mimeType)) {
                boolean main = false;
                boolean level41 = false;
                for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain) main = true;
                    if (pl.level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41) level41 = true;
                }
                if (main) {
                    format.setInteger(MediaFormat.KEY_PROFILE,
                            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
                    if (level41) {
                        format.setInteger(MediaFormat.KEY_LEVEL,
                                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41);
                    }
                    AppLog.i(TAG, "encoder profile=HEVC Main level41=" + level41);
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

        if (timestampWatermarkEnabled) {
            // Socket timestamps use CLOCK_MONOTONIC, like Android's System.nanoTime().
            // Use capture time rather than making queued frames look newer than they are.
            long ageNs = Math.max(0L, System.nanoTime() - frame.timestampNs);
            long wallTimeMs = System.currentTimeMillis() - ageNs / 1_000_000L;
            timestampWatermark.draw(nv12, width, height, colorFormat == COLOR_NV12, wallTimeMs);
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

        if (currentFile != null && currentFile.length() >= MIN_VALID_FILE_SIZE) {
            // 先去掉 .tmp 后缀（仍留在当前目录），再决定是留在U盘还是交给中转。
            File dest = new File(currentFile.getParentFile(),
                    currentFile.getName().replace(".mp4.tmp", ".mp4"));
            if (dest.exists()) dest.delete();
            if (!currentFile.renameTo(dest)) {
                AppLog.w(TAG, "segment rename failed " + currentFile.getName());
                dest = null;
            }
            if (dest != null && relayMode) {
                // 中转：源文件留在内部缓存，后台搬到U盘（空间不足会暂停并保留）。
                File target = new File(StorageHelper.getFinalVideoDir(context), dest.getName());
                try {
                    FileTransferManager.getInstance(context).addTransferTask(dest, target,
                            new FileTransferManager.TransferCallback() {
                                @Override public void onTransferComplete(File source, File t) {
                                    AppLog.i(TAG, "relay done " + t.getName());
                                }

                                @Override public void onTransferFailed(File source, File t,
                                                                       String error) {
                                    AppLog.w(TAG, "relay failed " + source.getName() + ": " + error);
                                }
                            });
                    AppLog.i(TAG, "segment queued for relay " + dest.getAbsolutePath()
                            + " size=" + dest.length());
                } catch (Throwable t) {
                    AppLog.e(TAG, "relay enqueue failed", t);
                }
            } else if (dest != null) {
                AppLog.i(TAG, "segment close " + dest.getAbsolutePath()
                        + " size=" + dest.length());
            }
        } else if (currentFile != null) {
            currentFile.delete();
            AppLog.w(TAG, "drop empty segment " + currentFile.getName());
        }
        if (relayMode) {
            // 中转失败重试时不应把半截文件给 U 盘：只清理本次的临时残留。
            File dir = relayDir();
            File[] leftovers = dir.listFiles((d, name) ->
                    name.endsWith(FileTransferManager.PART_SUFFIX));
            if (leftovers != null) {
                for (File f : leftovers) {
                    if (f.lastModified() < System.currentTimeMillis() - 10 * 60_000L) {
                        f.delete();
                    }
                }
            }
        }
        currentFile = null;
    }

    /** 当前是否走中转写入（只在U盘存储且开关开启时）。 */
    private boolean relayEnabled() {
        try {
            return new AppConfig(context).shouldUseRelayWrite();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 中转写入时的缓存目录，与 StorageHelper.getRecordingDir 保持一致。 */
    private File relayDir() {
        return new File(context.getCacheDir(), FileTransferManager.TEMP_VIDEO_DIR);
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

    private static int chooseColorFormat(MediaCodecInfo info, int width, int height,
                                         String mimeType) {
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
