package com.example;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.MinecraftClient;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public final class VisionBridge {
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 25991;

    private static volatile Socket socket;
    private static volatile PrintWriter out;
    private static volatile boolean connecting = false;
    private static volatile long lastConnectAttemptMs = 0L;
    private static int tickCounter = 0;

    private VisionBridge() {
    }

    public static void tick(MinecraftClient client) {
        if (client == null || client.player == null || client.world == null) {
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
            JsonObject msg = new JsonObject();
            msg.addProperty("x", client.player.getX());
            msg.addProperty("y", client.player.getY());
            msg.addProperty("z", client.player.getZ());
            msg.addProperty("yaw", client.player.getYaw());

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
        MinecraftClient mc = MinecraftClient.getInstance();
        if ("jump".equals(kind)) {
            mc.execute(() -> {
                if (mc.player != null && mc.player.isOnGround()) {
                    mc.player.jump();
                }
            });
        } else if ("stop".equals(kind)) {
            mc.execute(() -> {
                if (mc.options != null) {
                    mc.options.forwardKey.setPressed(false);
                    mc.options.backKey.setPressed(false);
                    mc.options.leftKey.setPressed(false);
                    mc.options.rightKey.setPressed(false);
                    mc.options.jumpKey.setPressed(false);
                }
            });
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
