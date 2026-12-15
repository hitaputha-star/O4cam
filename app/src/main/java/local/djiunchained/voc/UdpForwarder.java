package local.djiunchained.voc;

import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

import local.djiunchained.voc.protocol.H264AccessUnit;

/**
 * Forwards assembled Annex-B H.264 access units over UDP (for example to QGroundControl
 * "UDP h.264 Video Stream" on port 5600). Sending happens on its own thread so the USB
 * receive path is never blocked. When the queue overflows, queued data is dropped and
 * forwarding resumes at the next keyframe, which keeps latency low.
 */
public final class UdpForwarder {
    private static final String TAG = "VocUdpForward";
    private static final int QUEUE_SIZE = 6;
    private static final int CHUNK_BYTES = 1400;

    private final String host;
    private final int port;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_SIZE);
    private volatile boolean running;
    private volatile boolean waitingForKeyFrame = true;
    private Thread thread;

    public UdpForwarder(String host, int port) {
        this.host = host;
        this.port = port;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        thread = new Thread(this::run, "udp-forwarder");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void close() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
        queue.clear();
    }

    /** Call when the stream restarts so forwarding waits for a fresh keyframe. */
    public void resetStream() {
        queue.clear();
        waitingForKeyFrame = true;
    }

    public void offer(H264AccessUnit unit) {
        if (!running) {
            return;
        }
        if (waitingForKeyFrame) {
            if (!unit.keyFrame()) {
                return;
            }
            waitingForKeyFrame = false;
        }
        byte[] data = unit.data();
        if (unit.keyFrame() && unit.sps() != null && unit.pps() != null && !containsNal(data, 7)) {
            byte[] joined = new byte[unit.sps().length + unit.pps().length + data.length];
            System.arraycopy(unit.sps(), 0, joined, 0, unit.sps().length);
            System.arraycopy(unit.pps(), 0, joined, unit.sps().length, unit.pps().length);
            System.arraycopy(data, 0, joined, unit.sps().length + unit.pps().length, data.length);
            data = joined;
        }
        if (!queue.offer(data)) {
            queue.clear();
            waitingForKeyFrame = true;
        }
    }

    private void run() {
        try (DatagramSocket socket = new DatagramSocket()) {
            InetAddress address = InetAddress.getByName(host);
            while (running) {
                byte[] data = queue.take();
                for (int offset = 0; offset < data.length; offset += CHUNK_BYTES) {
                    int length = Math.min(CHUNK_BYTES, data.length - offset);
                    socket.send(new DatagramPacket(data, offset, length, address, port));
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            Log.w(TAG, "UDP forwarding stopped: " + e.getMessage());
        }
    }

    private static boolean containsNal(byte[] data, int nalType) {
        for (int i = 0; i + 3 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1
                    && (data[i + 3] & 0x1F) == nalType) {
                return true;
            }
        }
        return false;
    }
}
