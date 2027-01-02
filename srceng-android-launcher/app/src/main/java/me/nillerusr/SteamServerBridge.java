package me.nillerusr;

import android.util.Log;

import in.dragonbra.javasteam.enums.ERegionCode;
import in.dragonbra.javasteam.steam.handlers.steammasterserver.QueryDetails;
import in.dragonbra.javasteam.steam.handlers.steammasterserver.Server;
import in.dragonbra.javasteam.steam.handlers.steammasterserver.SteamMasterServer;
import in.dragonbra.javasteam.steam.handlers.steammasterserver.callback.QueryCallback;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Answers the engine's master server request with the server list from Steam master
 * The engine asks in engine/masterserver.cpp and then queries each server itself
 */
final class SteamServerBridge {
    private static final String TAG = "SteamServerBridge";
    // Not 127.0.0.1: the engine routes that address to its internal loopback buffers
    private static final String ADDRESS = "127.0.0.2";
    private static final int PORT = 27010;
    private static final int MAX_SERVERS = 200;   // keeps the reply in one packet
    private static final long CACHE_MS = 15000;

    private final SteamMasterServer master;
    private volatile DatagramSocket socket;
    private byte[] cached;
    private long cachedAt;

    SteamServerBridge(SteamMasterServer handler) {
        master = handler;
    }

    synchronized void start() {
        if (socket != null) {
            return;
        }
        try {
            socket = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(ADDRESS), PORT));
        } catch (IOException e) {
            Log.e(TAG, "Could not open the server list socket", e);
            return;
        }
        Thread thread = new Thread(this::run, "SteamServerBridge");
        thread.setDaemon(true);
        thread.start();
    }

    synchronized void stop() {
        if (socket != null) {
            socket.close();
            socket = null;
        }
    }

    private void run() {
        DatagramSocket open = socket;
        byte[] buffer = new byte[512];
        while (open != null && !open.isClosed()) {
            try {
                DatagramPacket request = new DatagramPacket(buffer, buffer.length);
                open.receive(request);
                // C2M_CLIENTQUERY '1' followed by the game directory
                String text = new String(buffer, 0, request.getLength(), StandardCharsets.US_ASCII);
                if (!text.startsWith("1tf")) {
                    continue;
                }
                byte[] reply = serverList();
                open.send(new DatagramPacket(reply, reply.length, request.getSocketAddress()));
            } catch (SocketException e) {
                return;   // closed by stop()
            } catch (Exception e) {
                // Not logged on yet or Steam did not answer, the engine asks again
                Log.w(TAG, "Server list request failed", e);
            }
        }
    }

    private byte[] serverList() throws Exception {
        long now = System.currentTimeMillis();
        if (cached != null && now - cachedAt < CACHE_MS) {
            return cached;
        }
        QueryDetails details = new QueryDetails(440, "\\appid\\440\\empty\\1",
                ERegionCode.World, null, MAX_SERVERS);
        QueryCallback result = master.serverQuery(details).toFuture().get(8, TimeUnit.SECONDS);
        cached = encode(result.getServers());
        cachedAt = System.currentTimeMillis();
        return cached;
    }

    /** M2C_QUERY: header, 'J', then address and port pairs ending in zeroes, little endian. */
    private static byte[] encode(List<Server> servers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < 4; i++) {
            out.write(0xFF);
        }
        out.write('J');
        int count = 0;
        for (Server server : servers) {
            InetSocketAddress endPoint = server.getEndPoint();
            byte[] ip = endPoint.getAddress().getAddress();
            // 169.254.x.x are relay (SDR) placeholders that can't be queried directly
            if (ip.length != 4 || ((ip[0] & 0xFF) == 169 && (ip[1] & 0xFF) == 254)) {
                continue;
            }
            for (int i = 3; i >= 0; i--) {
                out.write(ip[i]);
            }
            out.write(endPoint.getPort() & 0xFF);
            out.write(endPoint.getPort() >> 8);
            if (++count == MAX_SERVERS) {
                break;
            }
        }
        for (int i = 0; i < 6; i++) {
            out.write(0);
        }
        Log.i(TAG, "Passing " + count + " servers to the game");
        return out.toByteArray();
    }
}
