package com.example;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collection;

public final class VisionBridge {
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 25991;
    private static final double CHEST_RADIUS_XZ = 18.0;
    private static final double CHEST_RADIUS_Y = 8.0;

    private static volatile Socket socket;
    private static volatile PrintWriter out;
    private static volatile boolean connecting = false;
    private static volatile long lastConnectAttemptMs = 0L;
    private static int tickCounter = 0;
    private static JsonArray cachedChests = new JsonArray();

    private VisionBridge() {
    }

    public static void tick(Minecraft client) {
        if (client == null || client.player == null || client.level == null) {
            close();
            return;
        }

        if (++tickCounter % 2 != 0) {
            return;
        }

        if (socket == null || socket.isClosed() || !socket.isConnected()) {
            ensureConnect();
            return;
        }

        try {
            double px = client.player.getX();
            double py = client.player.getY();
            double pz = client.player.getZ();

            // Сканируем сундуки раз в ~10 отправок (~1 сек), чтобы не просаживать FPS
            if (tickCounter % 20 == 0) {
                cachedChests = scanChests(client.level, px, py, pz);
            }

            JsonObject msg = new JsonObject();
            msg.addProperty("x", px);
            msg.addProperty("y", py);
            msg.addProperty("z", pz);
            msg.addProperty("yaw", client.player.getYRot());
            msg.add("chests", cachedChests);

            PrintWriter w = out;
            if (w != null) {
                w.println(msg);
                w.flush();
                if (w.checkError()) {
                    close();
                }
            }
        } catch (Exception e) {
            close();
        }
    }

    private static JsonArray scanChests(Object level, double px, double py, double pz) {
        JsonArray arr = new JsonArray();
        try {
            // Пытаемся достать BlockEntity через chunk / level методы в зависимости от версии
            Method getChunkMethod = null;
            for (Method m : level.getClass().getMethods()) {
                if (m.getParameterCount() == 2 && m.getName().equals("getChunk")) {
                    getChunkMethod = m;
                    break;
                }
            }
            int minCx = (int) Math.floor((px - CHEST_RADIUS_XZ) / 16.0);
            int maxCx = (int) Math.floor((px + CHEST_RADIUS_XZ) / 16.0);
            int minCz = (int) Math.floor((pz - CHEST_RADIUS_XZ) / 16.0);
            int maxCz = (int) Math.floor((pz + CHEST_RADIUS_XZ) / 16.0);

            if (getChunkMethod != null) {
                for (int cx = minCx; cx <= maxCx; cx++) {
                    for (int cz = minCz; cz <= maxCz; cz++) {
                        Object chunk = getChunkMethod.invoke(level, cx, cz);
                        if (chunk == null) continue;
                        collectBlockEntitiesFromChunk(chunk, px, py, pz, arr);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    private static void collectBlockEntitiesFromChunk(Object chunk, double px, double py, double pz, JsonArray arr) {
        try {
            Method getPositions = chunk.getClass().getMethod("getBlockEntitiesPos");
            Object posSetObj = getPositions.invoke(chunk);
            if (!(posSetObj instanceof Collection<?> positions)) return;

            Method getBE = chunk.getClass().getMethod("getBlockEntity", positions.iterator().hasNext()
                    ? positions.iterator().next().getClass()
                    : Object.class);

            for (Object pos : positions) {
                if (pos == null) continue;
                Object be = getBE.invoke(chunk, pos);
                if (be == null) continue;
                String clsName = be.getClass().getSimpleName().toLowerCase();
                if (!clsName.contains("chest")) continue;

                double bx = ((Number) pos.getClass().getMethod("getX").invoke(pos)).doubleValue() + 0.5;
                double by = ((Number) pos.getClass().getMethod("getY").invoke(pos)).doubleValue();
                double bz = ((Number) pos.getClass().getMethod("getZ").invoke(pos)).doubleValue() + 0.5;

                if (Math.abs(bx - px) <= CHEST_RADIUS_XZ
                        && Math.abs(bz - pz) <= CHEST_RADIUS_XZ
                        && Math.abs(by - py) <= CHEST_RADIUS_Y) {
                    JsonObject c = new JsonObject();
                    c.addProperty("x", bx);
                    c.addProperty("y", by);
                    c.addProperty("z", bz);
                    arr.add(c);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void ensureConnect() {
        long now = System.currentTimeMillis();
        if (connecting || (now - lastConnectAttemptMs) < 1500L) {
            return;
        }
        connecting = true;
        lastConnectAttemptMs = now;

        Thread t = new Thread(() -> {
            Socket s = null;
            try {
                s = new Socket(HOST, PORT);
                s.setTcpNoDelay(true);

                PrintWriter w = new PrintWriter(
                        new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)),
                        false
                );
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8)
                );

                socket = s;
                out = w;

                String line;
                while ((line = in.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) {
                        continue;
                    }
                    try {
                        JsonObject cmd = JsonParser.parseString(line).getAsJsonObject();
                        String kind = cmd.has("cmd") ? cmd.get("cmd").getAsString() : "";
                        handleCommand(kind);
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (socket == s) {
                    close();
                } else if (s != null) {
                    try {
                        s.close();
                    } catch (Exception ignored) {
                    }
                }
                connecting = false;
            }
        }, "VisionBridge");

        t.setDaemon(true);
        t.start();
    }

    private static void handleCommand(String kind) {
        Minecraft mc = Minecraft.getInstance();
        if ("jump".equals(kind)) {
            mc.execute(() -> {
                if (mc.player != null && mc.player.onGround()) {
                    mc.player.jumpFromGround();
                }
            });
        } else if ("stop".equals(kind)) {
            mc.execute(() -> releaseMovementKeys(mc.options));
        }
    }

    private static void releaseMovementKeys(Options options) {
        if (options == null) {
            return;
        }
        String[] fieldNames = {"keyUp", "keyDown", "keyLeft", "keyRight", "keyJump"};
        for (String name : fieldNames) {
            try {
                Field f = Options.class.getField(name);
                Object keyMapping = f.get(options);
                if (keyMapping != null) {
                    keyMapping.getClass().getMethod("setDown", boolean.class).invoke(keyMapping, false);
                }
            } catch (Exception ignored) {
            }
        }
    }

    public static void close() {
        PrintWriter w = out;
        Socket s = socket;
        out = null;
        socket = null;
        if (w != null) {
            try {
                w.close();
            } catch (Exception ignored) {
            }
        }
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }
}
