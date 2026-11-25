package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.net.LocalServerSocket;
import android.net.LocalSocket;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.DataInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 用本地假 daemon 验证单客户端预览链路：
 * socket 帧 -> EvsRawClient -> native ARGB -> RGB_565 Bitmap。
 */
@RunWith(AndroidJUnit4.class)
public class EvsRawClientPreviewTest {

    @Test
    public void previewFrameFromFakeDaemon() throws Exception {
        final int w = 1280, h = 800;
        final int size = w * h * 2;
        final LocalServerSocket server = new LocalServerSocket("evcam_evs");
        final CountDownLatch accepted = new CountDownLatch(1);

        Thread serverThread = new Thread(() -> {
            try (LocalSocket socket = server.accept()) {
                accepted.countDown();
                OutputStream out = socket.getOutputStream();
                ByteBuffer header = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
                header.putInt(0x45564331);
                header.putInt(0);       // camera id
                header.putInt(w);
                header.putInt(h);
                header.putInt(0x56595559); // YUYV
                header.putInt(w * 2);
                header.putInt(size);
                header.putInt(0);
                header.putLong(1_000_000_000L);
                out.write(header.array());

                byte[] frame = new byte[size];
                for (int i = 0; i + 1 < frame.length; i += 2) {
                    frame[i] = (byte) 128;     // Y
                    frame[i + 1] = (byte) 128; // U/V
                }
                out.write(frame);
                out.flush();
                Thread.sleep(1500);
            } catch (Throwable ignored) {
            }
        }, "FakeEvsDaemon");
        serverThread.start();

        AtomicReference<Bitmap> received = new AtomicReference<>();
        CountDownLatch frameLatch = new CountDownLatch(1);
        EvsRawClient client = new EvsRawClient(new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {
            }
        }, true);
        client.setPreviewListener(new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {
                if (cameraId == 0 && received.compareAndSet(null, bitmap)) {
                    frameLatch.countDown();
                }
            }
        });
        client.start();

        assertTrue(accepted.await(3, TimeUnit.SECONDS));
        assertTrue(frameLatch.await(5, TimeUnit.SECONDS));
        Bitmap bitmap = received.get();
        assertNotNull(bitmap);
        assertEquals(640, bitmap.getWidth());
        assertEquals(400, bitmap.getHeight());
        assertEquals(Bitmap.Config.RGB_565, bitmap.getConfig());
        int pixel = bitmap.getPixel(10, 10);
        // RGB_565 会把 128 量化到 132 左右，允许 ±4。
        assertEquals(0xff, (pixel >>> 24) & 0xff);
        assertTrue(Math.abs(((pixel >> 16) & 0xff) - 128) <= 4);
        assertTrue(Math.abs(((pixel >> 8) & 0xff) - 128) <= 4);
        assertTrue(Math.abs((pixel & 0xff) - 128) <= 4);

        client.setPreviewListener(null);
        client.stop();
        server.close();
    }
}
