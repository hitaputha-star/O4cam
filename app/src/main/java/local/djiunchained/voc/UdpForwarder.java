package local.djiunchained.voc;

import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

import local.djiunchained.voc.protocol.H264AccessUnit;

/**
 * Forwards assembled Annex-B H.264 access units as RTP (RFC 6184, payload type 96) over UDP,
 * which is what QGroundControl "UDP h.264 Video Stream" (port 5600) expects.
 * Sending happens on its own thread so the USB receive path is never blocked. When the queue
 * overflows, queued data is dropped and forwarding resumes at the next keyframe.
 */
public final class UdpForwarder {
    private static final String TAG = "VocUdpForward";
    private static final int QUEUE_SIZE = 6;
    private static final int MAX_PAYLOAD = 1200;   // RTP payload bytes per packet (safe MTU)
    private static final int RTP_HEADER = 12;
    private static final int PAYLOAD_TYPE = 96;

    private final String host;
    private final int port;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_SIZE);
    private volatile boolean running;
    private volatile boolean waitingForKeyFrame = true;
    private Thread thread;

    // RTP state (only touched by the sender thread)
    private int sequence = new SecureRandom().nextInt(0x10000);
    private final int ssrc = new SecureRandom().nextInt();
    private final long startNanos = System.nanoTime();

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
                sendAccessUnit(data, address, new PacketSink() {
                    @Override
                    public void send(byte[] buf, int len) throws IOException {
                        socket.send(new DatagramPacket(buf, 0, len, address, port));
                    }
                });
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            Log.w(TAG, "UDP forwarding stopped: " + e.getMessage());
        }
    }

    interface PacketSink {
        void send(byte[] buf, int len) throws IOException;
    }

    /** Splits one Annex-B access unit into NAL units and sends them as RTP packets. */
    void sendAccessUnit(byte[] data, InetAddress address, PacketSink sink) throws IOException {
        long elapsedUs = (System.nanoTime() - startNanos) / 1000L;
        int timestamp = (int) (elapsedUs * 9L / 100L);      // 90 kHz clock
        // find NAL boundaries
        int[] starts = new int[256];
        int[] ends = new int[256];
        int count = 0;
        int i = 0;
        int n = data.length;
        int nalStart = -1;
        while (i + 2 < n) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                if (nalStart >= 0 && count < 256) {
                    starts[count] = nalStart;
                    ends[count] = trimZeros(data, nalStart, i);
                    count++;
                }
                nalStart = i + 3;
                i += 3;
            } else {
                i++;
            }
        }
        if (nalStart >= 0 && nalStart < n && count < 256) {
            starts[count] = nalStart;
            ends[count] = trimZeros(data, nalStart, n);
            count++;
        }
        for (int k = 0; k < count; k++) {
            int s = starts[k];
            int len = ends[k] - s;
            if (len <= 0) {
                continue;
            }
            int type = data[s] & 0x1F;
            if (type == 9) {
                continue;                                  // access unit delimiter: not needed
            }
            boolean lastNal = true;
            for (int m = k + 1; m < count; m++) {
                if (ends[m] - starts[m] > 0 && (data[starts[m]] & 0x1F) != 9) {
                    lastNal = false;
                    break;
                }
            }
            sendNal(data, s, len, timestamp, lastNal, sink);
        }
    }

    private static int trimZeros(byte[] d, int start, int end) {
        while (end > start && d[end - 1] == 0) {
            end--;
        }
        return end;
    }

    private void sendNal(byte[] d, int s, int len, int ts, boolean lastNal, PacketSink sink)
            throws IOException {
        byte[] buf = new byte[RTP_HEADER + MAX_PAYLOAD + 2];
        if (len <= MAX_PAYLOAD) {
            header(buf, ts, lastNal);
            System.arraycopy(d, s, buf, RTP_HEADER, len);
            sink.send(buf, RTP_HEADER + len);
            return;
        }
        int nalHeader = d[s] & 0xFF;
        int fuIndicator = (nalHeader & 0xE0) | 28;          // FU-A
        int nalType = nalHeader & 0x1F;
        int pos = s + 1;                                    // NAL header byte is not repeated
        int remaining = len - 1;
        boolean first = true;
        while (remaining > 0) {
            int chunk = Math.min(MAX_PAYLOAD - 2, remaining);
            boolean last = chunk == remaining;
            header(buf, ts, lastNal && last);
            buf[RTP_HEADER] = (byte) fuIndicator;
            buf[RTP_HEADER + 1] = (byte) ((first ? 0x80 : 0) | (last ? 0x40 : 0) | nalType);
            System.arraycopy(d, pos, buf, RTP_HEADER + 2, chunk);
            sink.send(buf, RTP_HEADER + 2 + chunk);
            pos += chunk;
            remaining -= chunk;
            first = false;
        }
    }

    private void header(byte[] b, int ts, boolean marker) {
        b[0] = (byte) 0x80;                                 // V=2
        b[1] = (byte) ((marker ? 0x80 : 0) | PAYLOAD_TYPE);
        b[2] = (byte) (sequence >> 8);
        b[3] = (byte) sequence;
        sequence = (sequence + 1) & 0xFFFF;
        b[4] = (byte) (ts >> 24);
        b[5] = (byte) (ts >> 16);
        b[6] = (byte) (ts >> 8);
        b[7] = (byte) ts;
        b[8] = (byte) (ssrc >> 24);
        b[9] = (byte) (ssrc >> 16);
        b[10] = (byte) (ssrc >> 8);
        b[11] = (byte) ssrc;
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
