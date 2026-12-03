package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.net.LocalServerSocket;
import android.net.LocalSocket;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Run on an isolated Android test device with no AVM service. */
@RunWith(AndroidJUnit4.class)
public class EvsRawClientAvmReconnectTest {
    private static final byte[] PAYLOAD = {16, (byte) 128, 16, (byte) 128};

    @Test
    public void reconnectsAfterPartialFrameAndReceivesAllFourCameras() throws Exception {
        CountDownLatch partialFrameSent = new CountDownLatch(1);
        CountDownLatch disconnect = new CountDownLatch(1);
        CountDownLatch allFrames = new CountDownLatch(4);
        CountDownLatch finish = new CountDownLatch(1);
        AtomicInteger connections = new AtomicInteger();
        AtomicInteger cameras = new AtomicInteger();
        EvsRawClient client = new EvsRawClient(new EvsRawClient.Listener() {
            @Override public void onFrame(int cameraId, Bitmap bitmap) {}

            @Override public void onConnectionChanged(boolean connected) {
                if (connected) {
                    connections.incrementAndGet();
                } else {
                    disconnect.countDown();
                }
            }
        }, false, EvsRawClient.SOCKET_AVM);
        client.setRawListener((id, frame) -> {
            cameras.getAndUpdate(mask -> mask | (1 << id));
            allFrames.countDown();
        });

        ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "FakeAvmProducer");
            thread.setDaemon(true);
            return thread;
        });
        try (LocalServerSocket server = new LocalServerSocket(EvsRawClient.SOCKET_AVM)) {
            Future<?> producer = worker.submit(() -> {
                try (LocalSocket stalled = server.accept()) {
                    writeFrame(stalled.getOutputStream(), 0, 1);
                    partialFrameSent.countDown();
                    // Keep the first peer open so EOF cannot trigger the reconnect.
                    try (LocalSocket recovered = server.accept()) {
                        OutputStream out = recovered.getOutputStream();
                        for (int id = 0; id < 4; id++) {
                            writeFrame(out, id, PAYLOAD.length);
                        }
                        assertTrue(finish.await(20, TimeUnit.SECONDS));
                    }
                }
                return null;
            });

            try {
                client.start();
                assertTrue("fake producer never sent a partial frame",
                        partialFrameSent.await(5, TimeUnit.SECONDS));
                assertTrue("client did not time out the stalled read",
                        disconnect.await(15, TimeUnit.SECONDS));
                assertTrue("client did not receive the recovered stream",
                        allFrames.await(8, TimeUnit.SECONDS));
                assertEquals(2, connections.get());
                assertEquals(0b1111, cameras.get());
                assertEquals("1/1/1/1", client.getFrameCountSummary());
            } finally {
                finish.countDown();
                client.stop();
            }
            producer.get(5, TimeUnit.SECONDS);
        } finally {
            worker.shutdownNow();
        }
    }

    private static void writeFrame(OutputStream out, int cameraId, int payloadBytes)
            throws IOException {
        ByteBuffer header = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(0x45564331);
        header.putInt(cameraId);
        header.putInt(2); // width
        header.putInt(1); // height
        header.putInt(0x56595559); // YUYV
        header.putInt(4); // stride
        header.putInt(PAYLOAD.length);
        header.putInt(0); // flags
        header.putLong(1_000_000_000L);
        out.write(header.array());
        out.write(PAYLOAD, 0, payloadBytes);
        out.flush();
    }
}
