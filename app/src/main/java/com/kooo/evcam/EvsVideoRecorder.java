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
 *   YUYV -> NV12/I420 -> MediaCodec(H.264) -> MediaMuxer
 *
 * 分段、目录、命名由 {@link EvsRecordingManager} 统一控制，
 * 存储清理复用 EVCam 现有的 {@link StorageCleanupManager}。
 */
public class EvsVideoRecorder {

    private static final String TAG = "EvsVideoRecorder";

    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int I_FRAME_INTERVAL_SEC = 2;
    // 4 路同时编码对车机 SoC 压力很大，降到 5fps / 1.5Mbps：
    // 文件更小，也更不容易和原生 360 抢硬件编码器。
    private static final int BITRATE = 1_000_000;   // 每路 1.0Mbps
    private static final int FRAME_RATE = 3;        // 3fps：降低 4 路编码负载和文件大小
    private static final long MIN_FRAME_INTERVAL_NS = 1_000_000_000L / FRAME_RATE;
    private static final int POOL_SIZE = 3;
    private static final long MIN_VALID_FILE_SIZE = 1024;

    private static final int COLOR_NV12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar; // 21
    private static final int COLOR_I420 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;     // 19

    private static class Frame {
        byte[] data;
        int size;
        long timestampNs;
    }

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

    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(2);
    private final ArrayBlockingQueue<byte[]> freeBuffers = new ArrayBlockingQueue<>(POOL_SIZE);
    private byte[] nv12;
    private int colorFormat = COLOR_NV12;
    private volatile boolean running;
    /** 只接受约 3fps 的帧，进一步降低编码负载。 */
    private long lastQueuedNs = 0;

    public EvsVideoRecorder(Context context, String position, int width, int height) {
        this.context = context.getApplicationContext();
        this.position = position;
        this.width = width;
        this.height = height;
        for (int i = 0; i < POOL_SIZE; i++) {
            freeBuffers.offer(new byte[width * height * 2]);
        }
        nv12 = new byte[width * height * 3 / 2];
    }

    public void start(String timestamp) {
        if (running) return;
        running = true;
        thread = new HandlerThread("EvsRecorder-" + position,
                Process.THREAD_PRIORITY_BACKGROUND);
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
        queue.clear();
    }

    /**
     * 由 EvsRawClient 的读线程调用；这里只做一次内存拷贝，绝不阻塞读线程。
     */
    public void pushFrame(byte[] data, int size, long timestampNs) {
        if (!running || data == null || size <= 0) return;
        // daemon 仍按 5fps 送，这里只取约 3fps 编码。
        if (timestampNs - lastQueuedNs < MIN_FRAME_INTERVAL_NS) return;
        lastQueuedNs = timestampNs;
        byte[] buf = freeBuffers.poll();
        if (buf == null || buf.length < size) {
            // 编码跟不上，丢帧保读线程。
            if (buf != null) freeBuffers.offer(buf);
            return;
        }
        System.arraycopy(data, 0, buf, 0, size);
        Frame frame = new Frame();
        frame.data = buf;
        frame.size = size;
        frame.timestampNs = timestampNs;
        if (!queue.offer(frame)) {
            freeBuffers.offer(buf);
        }
    }

    private void clearQueue() {
        Frame frame;
        while ((frame = queue.poll()) != null) {
            freeBuffers.offer(frame.data);
        }
    }

    private void openSegment(String timestamp) {
        if (!running) return;
        try {
            File dir = StorageHelper.getFinalVideoDir(context);
            if (dir == null || (!dir.exists() && !dir.mkdirs())) {
                AppLog.e(TAG, "no video dir");
                return;
            }
            // 先写 .mp4.tmp，close 时再改名。这样回放列表不会看到
            // 正在写入、没有 moov 的半成品 mp4。
            cleanupStaleTemp(dir);
            currentFile = new File(dir, timestamp + "_" + position + ".mp4.tmp");

            encoder = MediaCodec.createEncoderByType(MIME);
            colorFormat = chooseColorFormat(encoder.getCodecInfo(), width, height);
            if (colorFormat < 0) {
                AppLog.e(TAG, "no supported YUV color format for " + MIME);
                encoder.release();
                encoder = null;
                return;
            }

            MediaFormat format = MediaFormat.createVideoFormat(MIME, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
            format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SEC);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(currentFile.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            trackIndex = -1;
            muxerStarted = false;
            segmentStartNs = System.nanoTime();

            AppLog.i(TAG, "segment open " + currentFile.getAbsolutePath()
                    + " fmt=" + colorFormat);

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
        try {
            drainEncoder(false);

            Frame frame = queue.poll(20, TimeUnit.MILLISECONDS);
            if (frame != null) {
                encodeFrame(frame);
                freeBuffers.offer(frame.data);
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

    private void encodeFrame(Frame frame) {
        if (encoder == null) return;
        int inputIndex;
        try {
            inputIndex = encoder.dequeueInputBuffer(0);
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

        long ptsUs = (frame.timestampNs - segmentStartNs) / 1000L;
        if (ptsUs < 0) ptsUs = 0;
        encoder.queueInputBuffer(inputIndex, 0, size, ptsUs, 0);
    }

    private void drainEncoder(boolean endOfStream) {
        if (encoder == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int guard = 0;
        while (guard++ < 64) {
            int outIndex;
            try {
                outIndex = encoder.dequeueOutputBuffer(info, 0);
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
            if (out != null && info.size > 0) {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    info.size = 0;
                }
                if (info.size > 0 && muxerStarted && trackIndex >= 0) {
                    out.position(info.offset);
                    out.limit(info.offset + info.size);
                    muxer.writeSampleData(trackIndex, out, info);
                }
            }
            encoder.releaseOutputBuffer(outIndex, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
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

    private static int chooseColorFormat(MediaCodecInfo info, int width, int height) {
        try {
            MediaCodecInfo.CodecCapabilities caps =
                    info.getCapabilitiesForType(MIME);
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
