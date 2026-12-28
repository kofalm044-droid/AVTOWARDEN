package com.example;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ExampleMod implements ClientModInitializer {
    private enum State {
        IDLE,
        MOVE_TO_CHEST,
        OPENING_CHEST,
        LOOTING,
        MOVE_TO_SAFE_ZONE,
        WAIT_PVP,
        DONE
    }

    private static final Pattern TIMER_MMSS = Pattern.compile("\\b(\\d{1,2}):(\\d{2})\\b");
    private static final Pattern TIMER_SEC = Pattern.compile("\\b(\\d{1,3})\\s*(?:с|сек|s|sec)\\b", Pattern.CASE_INSENSITIVE);
    private static final int VISION_PORT = 25991;

    private static boolean initialized;
    private static boolean visionServerStarted;

    private static KeyMapping toggleKey;
    private static KeyMapping addChestKey;
    private static KeyMapping menuKey;
    private static KeyMapping scanTimerKey;
    private static KeyMapping safeZoneKey;

    private static boolean enabled;
    private static boolean botControllingMovement;
    private static boolean wasToggleDown;
    private static boolean wasAddChestDown;
    private static boolean wasScanDown;
    private static boolean wasSafeZoneDown;

    private static State state = State.IDLE;
    private static int targetChestCount = 4;
    private static int lootedInCycle;
    private static int chestIndex;
    private static int pvpTicks;
    private static int lootCooldown;
    private static int openWaitTicks;
    private static int stuckTicks;
    private static int unstuckTicks;
    private static int strafeSide = 1;
    private static int progressTicks;
    private static int visionSkipStrikes;
    private static double bestDistToTargetSq = Double.MAX_VALUE;
    private static int pathRecalcCooldown;
    private static Vec3 lastPos = Vec3.ZERO;

    private static BlockPos safeZonePos = null;
    private static BlockPos activeChestTarget = null;
    private static BlockPos currentGoalStandPos = null;
    private static final List<BlockPos> chests = new ArrayList<>();
    private static final Set<BlockPos> lootedThisCycle = new HashSet<>();
    private static final Set<BlockPos> unreachableThisCycle = new HashSet<>();
    private static final List<BlockPos> currentPath = new ArrayList<>();
    private static final ConcurrentLinkedQueue<String> visionSignals = new ConcurrentLinkedQueue<>();

    @Override
    public void onInitializeClient() {
        if (initialized) {
            return;
        }
        initialized = true;

        loadConfig();
        startVisionListener();

        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.wardenbot.toggle", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_J, KeyMapping.Category.MISC));
        addChestKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.wardenbot.add_chest", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_K, KeyMapping.Category.MISC));
        menuKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.wardenbot.menu", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_U, KeyMapping.Category.MISC));
        scanTimerKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.wardenbot.scan_timer", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_I, KeyMapping.Category.MISC));
        safeZoneKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.wardenbot.safe_zone", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_H, KeyMapping.Category.MISC));

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(Minecraft client) {
        if (pvpTicks > 0) pvpTicks--;
        if (lootCooldown > 0) lootCooldown--;
        if (pathRecalcCooldown > 0) pathRecalcCooldown--;

        while (menuKey != null && menuKey.consumeClick()) {
            if (client.screen == null) {
                client.setScreen(new WardenScreen());
            }
        }

        if (client.player == null || client.level == null) {
            releaseBotMovement(client);
            return;
        }

        pollVisionSignals(client);

        if (isJustPressed(addChestKey, 1)) {
            BlockPos pos = findNearestChestOrFallback(client, client.player.blockPosition());
            chests.add(pos);
            saveConfig();
            logChat(client, "Добавлен сундук: " + pos.toShortString());
        }

        if (isJustPressed(scanTimerKey, 2)) {
            BlockPos anchor = chests.isEmpty() ? client.player.blockPosition() : chests.get(chestIndex % chests.size());
            debugNearbyTimers(client, anchor);
        }

        if (isJustPressed(safeZoneKey, 3)) {
            safeZonePos = client.player.blockPosition();
            saveConfig();
            logChat(client, "Safe Zone сохранена: " + safeZonePos.toShortString());
        }

        if (isJustPressed(toggleKey, 0)) {
            enabled = !enabled;
            if (!enabled) {
                releaseBotMovement(client);
                state = State.IDLE;
                resetTargetState();
            } else {
                startNewCycle(client.player);
                logChat(client, "WardenBot ON (цель: " + targetChestCount + " сундуков)");
            }
            saveConfig();
        }

        if (!enabled || client.gameMode == null || client.screen instanceof WardenScreen) {
            releaseBotMovement(client);
            return;
        }

        tickBot(client, client.player);
    }

    private static void startVisionListener() {
        if (visionServerStarted) return;
        visionServerStarted = true;

        Thread t = new Thread(() -> {
            try (ServerSocket server = new ServerSocket(VISION_PORT, 16, InetAddress.getByName("127.0.0.1"))) {
                while (true) {
                    try (Socket client = server.accept();
                         BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))) {
                        String line = reader.readLine();
                        if (line != null && !line.isBlank()) {
                            visionSignals.add(line.trim().toUpperCase(Locale.ROOT));
                        }
                    } catch (Exception ignored) {
                    }
                }
            } catch (Exception ignored) {
            }
        }, "WardenBot-VisionListener");
        t.setDaemon(true);
        t.start();
    }

    private static void pollVisionSignals(Minecraft client) {
        String signal;
        while ((signal = visionSignals.poll()) != null) {
            if (!enabled || client.player == null) continue;
            if (state != State.MOVE_TO_CHEST && state != State.MOVE_TO_SAFE_ZONE) continue;

            if ("STUCK".equals(signal) || "WALL".equals(signal)) {
                unstuckTicks = Math.max(unstuckTicks, 10);
                strafeSide = -strafeSide;
                currentPath.clear();
                pathRecalcCooldown = 0;
                visionSkipStrikes++;
                logChat(client, "Vision " + signal + " -> откат и пересчёт пути");

                if (state == State.MOVE_TO_CHEST && activeChestTarget != null && visionSkipStrikes >= 3) {
                    unreachableThisCycle.add(activeChestTarget);
                    logChat(client, "Vision: пропускаю " + activeChestTarget.toShortString());
                    resetTargetState();
                }
            }
        }
    }

    private static void resetTargetState() {
        currentPath.clear();
        activeChestTarget = null;
        currentGoalStandPos = null;
        stuckTicks = 0;
        unstuckTicks = 0;
        progressTicks = 0;
        visionSkipStrikes = 0;
        bestDistToTargetSq = Double.MAX_VALUE;
        pathRecalcCooldown = 0;
    }

    private static void startNewCycle(Player player) {
        lootedInCycle = 0;
        lootedThisCycle.clear();
        unreachableThisCycle.clear();
        resetTargetState();
        pvpTicks = 0;
        openWaitTicks = 0;
        lastPos = player.position();
        state = State.MOVE_TO_CHEST;
    }

    private static boolean isJustPressed(KeyMapping mapping, int id) {
        if (mapping == null) return false;
        boolean down = mapping.isDown();
        boolean prev;
        if (id == 1) {
            prev = wasAddChestDown;
            wasAddChestDown = down;
        } else if (id == 2) {
            prev = wasScanDown;
            wasScanDown = down;
        } else if (id == 3) {
            prev = wasSafeZoneDown;
            wasSafeZoneDown = down;
        } else {
            prev = wasToggleDown;
            wasToggleDown = down;
        }
        while (mapping.consumeClick()) { /* drain */ }
        return down && !prev;
    }

    private static void tickBot(Minecraft client, Player player) {
        if (state == State.WAIT_PVP) {
            releaseBotMovement(client);
            if (pvpTicks <= 0) {
                if (client.getConnection() != null) {
                    client.getConnection().sendCommand("home 1");
                }
                logChat(client, "30с прошло -> отправлено /home 1");
                state = State.DONE;
                enabled = false;
                saveConfig();
            }
            return;
        }

        if (state == State.MOVE_TO_SAFE_ZONE) {
            if (safeZonePos == null) {
                safeZonePos = player.blockPosition().offset(16, 0, 16);
            }
            Vec3 target = Vec3.atCenterOf(safeZonePos);
            if (player.distanceToSqr(target) > 2.5 * 2.5) {
                followPathToward(client, player, safeZonePos, 2.5, false);
                return;
            }
            releaseBotMovement(client);
            pvpTicks = 30 * 20;
            state = State.WAIT_PVP;
            logChat(client, "В Safe Zone, ждём 30с до /home 1");
            return;
        }

        if (state == State.OPENING_CHEST && player instanceof LocalPlayer localPlayer) {
            releaseBotMovement(client);
            openWaitTicks++;
            AbstractContainerMenu menu = localPlayer.containerMenu;
            if (menu != null && menu != localPlayer.inventoryMenu) {
                state = State.LOOTING;
                lootQuick(client, localPlayer);
                lootedThisCycle.add(activeChestTarget);
                lootedInCycle++;
                lootCooldown = 14;
                openWaitTicks = 0;
                resetTargetState();
                logChat(client, "Сундук открыт и залутан (" + lootedInCycle + "/" + targetChestCount + ")");

                if (lootedInCycle >= targetChestCount) {
                    state = State.MOVE_TO_SAFE_ZONE;
                    logChat(client, "Цель достигнута -> идём в Safe Zone");
                } else {
                    state = State.MOVE_TO_CHEST;
                }
                return;
            }

            if (openWaitTicks > 25) {
                if (activeChestTarget != null) {
                    unreachableThisCycle.add(activeChestTarget);
                    logChat(client, "Не удалось открыть сундук " + activeChestTarget.toShortString() + ", пропускаем");
                }
                resetTargetState();
                openWaitTicks = 0;
                state = State.MOVE_TO_CHEST;
            }
            return;
        }

        if (lootedInCycle >= targetChestCount) {
            releaseBotMovement(client);
            state = State.MOVE_TO_SAFE_ZONE;
            logChat(client, "Залутано " + lootedInCycle + " сундуков -> идём в Safe Zone");
            return;
        }

        BlockPos target = activeChestTarget;
        if (target == null || lootedThisCycle.contains(target) || unreachableThisCycle.contains(target)) {
            target = findNextChest(client, player);
            if (target == null) {
                releaseBotMovement(client);
                state = State.MOVE_TO_SAFE_ZONE;
                logChat(client, "Доступных сундуков нет -> идём в Safe Zone");
                return;
            }
            resetTargetState();
            activeChestTarget = target;
            currentGoalStandPos = findStandPosNearChest(client, player, target);
            bestDistToTargetSq = player.distanceToSqr(Vec3.atCenterOf(target));
            logChat(client, "Цель зафиксирована: " + target.toShortString());
        }

        Vec3 center = Vec3.atCenterOf(target);
        double distSq = player.distanceToSqr(center);
        boolean hasLine = hasClearReach(player, target);

        if (distSq > 4.2 * 4.2 || !hasLine) {
            state = State.MOVE_TO_CHEST;
            BlockPos standGoal = currentGoalStandPos != null ? currentGoalStandPos : target;
            followPathToward(client, player, standGoal, 3.6, true);

            if (distSq + 2.25 < bestDistToTargetSq) {
                bestDistToTargetSq = distSq;
                progressTicks = 0;
            } else {
                progressTicks++;
            }

            if (progressTicks > 240) {
                unreachableThisCycle.add(target);
                logChat(client, "Не могу подойти к " + target.toShortString() + ", пропускаю");
                resetTargetState();
            }
            return;
        }

        releaseBotMovement(client);
        if (lootCooldown <= 0 && player instanceof LocalPlayer localPlayer) {
            facePos(localPlayer, center);
            localPlayer.swing(InteractionHand.MAIN_HAND);
            BlockHitResult hit = new BlockHitResult(center, Direction.UP, target, false);
            client.gameMode.useItemOn(localPlayer, InteractionHand.MAIN_HAND, hit);
            state = State.OPENING_CHEST;
            openWaitTicks = 0;
            logChat(client, "Открываю сундук " + target.toShortString());
        }
    }

    private static BlockPos findStandPosNearChest(Minecraft client, Player player, BlockPos chest) {
        if (client.level == null) return chest;
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        int[][] offsets = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
        };
        for (int dy = 0; dy >= -2; dy--) {
            for (int[] o : offsets) {
                BlockPos cand = chest.offset(o[0], dy, o[1]);
                if (isWalkable(client, cand)) {
                    double d = player.blockPosition().distSqr(cand);
                    if (d < bestDist) {
                        bestDist = d;
                        best = cand;
                    }
                }
            }
            if (best != null) return best;
        }
        return chest;
    }

    private static boolean hasClearReach(Player player, BlockPos target) {
        double dy = (target.getY() + 0.5) - player.getEyeY();
        return Math.abs(dy) <= 3.5;
    }

    private static BlockPos findNextChest(Minecraft client, Player player) {
        if (!chests.isEmpty()) {
            int bestIdx = -1;
            int bestSeconds = Integer.MAX_VALUE;
            double bestDist = Double.MAX_VALUE;

            for (int i = 0; i < chests.size(); i++) {
                BlockPos pos = chests.get(i);
                if (lootedThisCycle.contains(pos) || unreachableThisCycle.contains(pos)) continue;
                Integer sec = readStandTimerSeconds(client, pos);
                double dist = player.distanceToSqr(Vec3.atCenterOf(pos));
                if (sec != null) {
                    if (sec < bestSeconds || (sec == bestSeconds && dist < bestDist)) {
                        bestSeconds = sec;
                        bestDist = dist;
                        bestIdx = i;
                    }
                } else if (bestSeconds == Integer.MAX_VALUE && dist < bestDist) {
                    bestDist = dist;
                    bestIdx = i;
                }
            }
            if (bestIdx >= 0) {
                chestIndex = bestIdx;
                return chests.get(bestIdx);
            }
        }

        if (client.level == null) return null;
        BlockPos origin = player.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -24; dx <= 24; dx++) {
            for (int dy = -8; dy <= 16; dy++) {
                for (int dz = -24; dz <= 24; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (lootedThisCycle.contains(p) || unreachableThisCycle.contains(p)) continue;
                    BlockState st = client.level.getBlockState(p);
                    if (st.is(Blocks.CHEST) || st.is(Blocks.TRAPPED_CHEST) || st.is(Blocks.BARREL)) {
                        double d = player.distanceToSqr(Vec3.atCenterOf(p));
                        if (d < bestDist) {
                            bestDist = d;
                            best = p;
                        }
                    }
                }
            }
        }
        return best;
    }

    private static BlockPos findNearestChestOrFallback(Minecraft client, BlockPos origin) {
        if (client.level != null) {
            BlockPos best = null;
            double bestDist = Double.MAX_VALUE;
            for (int dx = -5; dx <= 5; dx++) {
                for (int dy = -3; dy <= 8; dy++) {
                    for (int dz = -5; dz <= 5; dz++) {
                        BlockPos p = origin.offset(dx, dy, dz);
                        BlockState st = client.level.getBlockState(p);
                        if (st.is(Blocks.CHEST) || st.is(Blocks.TRAPPED_CHEST) || st.is(Blocks.BARREL)) {
                            double d = p.distSqr(origin);
                            if (d < bestDist) {
                                bestDist = d;
                                best = p;
                            }
                        }
                    }
                }
            }
            if (best != null) return best;
        }
        return origin.below();
    }

    private static void followPathToward(Minecraft client, Player player, BlockPos goal, double stopRadius, boolean checkChestReach) {
        if (client.level == null) return;
        BlockPos start = player.blockPosition();

        if (unstuckTicks > 0) {
            unstuckTicks--;
            setBotMovement(client, false, false);
            if (client.options != null) {
                if (client.options.keyDown != null) client.options.keyDown.setDown(true);
                if (client.options.keyLeft != null) client.options.keyLeft.setDown(strafeSide < 0);
                if (client.options.keyRight != null) client.options.keyRight.setDown(strafeSide > 0);
                if (client.options.keyJump != null) client.options.keyJump.setDown(player.onGround());
            }
            return;
        }

        if (client.options != null) {
            if (client.options.keyDown != null) client.options.keyDown.setDown(false);
            if (client.options.keyLeft != null) client.options.keyLeft.setDown(false);
            if (client.options.keyRight != null) client.options.keyRight.setDown(false);
        }

        if (currentPath.isEmpty() || pathRecalcCooldown <= 0) {
            currentPath.clear();
            currentPath.addAll(computeAStar(client, start, goal));
            pathRecalcCooldown = 26;
        }

        while (!currentPath.isEmpty()) {
            BlockPos node = currentPath.get(0);
            Vec3 nodeCenter = Vec3.atCenterOf(node);
            if (player.position().distanceTo(nodeCenter) < 1.45 && Math.abs(player.getY() - node.getY()) < 1.4) {
                currentPath.remove(0);
            } else {
                break;
            }
        }

        Vec3 targetVec = currentPath.isEmpty() ? Vec3.atCenterOf(goal) : Vec3.atCenterOf(currentPath.get(0));
        boolean climbing = isNearClimbable(client, player);
        double dyToTarget = targetVec.y - player.getY();

        Vec3 diff = targetVec.subtract(player.position());
        Vec3 horizDir = new Vec3(diff.x, 0, diff.z);
        if (horizDir.lengthSqr() > 1.0e-4) {
            Vec3 dir = horizDir.normalize();
            double aimY = climbing && dyToTarget > 0.15 ? 1.8 : 0.0;
            Vec3 aimPoint = player.getEyePosition(1.0F).add(dir.scale(3.0)).add(0, aimY, 0);
            facePosSmooth(player, aimPoint, 24.0F);
        }

        boolean canSprint = !climbing && canSprint(player);
        setBotMovement(client, true, canSprint);

        boolean needJump = (climbing && dyToTarget > 0.1)
                || (dyToTarget > 0.55)
                || player.horizontalCollision;
        if (client.options != null && client.options.keyJump != null) {
            client.options.keyJump.setDown(needJump);
        }

        if (player.position().distanceToSqr(lastPos) < 0.04) {
            stuckTicks++;
            if (stuckTicks >= 20) {
                unstuckTicks = 7;
                strafeSide = -strafeSide;
                currentPath.clear();
                pathRecalcCooldown = 0;
                stuckTicks = 0;
            }
        } else {
            stuckTicks = 0;
            lastPos = player.position();
        }

        if (checkChestReach && activeChestTarget != null) {
            double chestDistSq = player.distanceToSqr(Vec3.atCenterOf(activeChestTarget));
            if (chestDistSq <= 4.2 * 4.2 && hasClearReach(player, activeChestTarget)) {
                releaseBotMovement(client);
                return;
            }
        }

        if (player.distanceToSqr(Vec3.atCenterOf(goal)) <= stopRadius * stopRadius) {
            releaseBotMovement(client);
        }
    }

    private static boolean isNearClimbable(Minecraft client, Player player) {
        if (player.onClimbable()) return true;
        BlockPos p = player.blockPosition();
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (isClimbableBlock(client.level.getBlockState(p.offset(dx, dy, dz)))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isClimbableBlock(BlockState st) {
        return st.is(Blocks.LADDER)
                || st.is(Blocks.VINE)
                || st.is(Blocks.SCAFFOLDING)
                || st.is(Blocks.TWISTING_VINES)
                || st.is(Blocks.WEEPING_VINES)
                || st.is(Blocks.CAVE_VINES)
                || st.is(Blocks.CAVE_VINES_PLANT);
    }

    private static List<BlockPos> computeAStar(Minecraft client, BlockPos start, BlockPos goal) {
        if (client.level == null) return Collections.emptyList();
        final int maxNodes = 450;
        final int maxRangeXZ = 22;
        final int maxRangeY = 16;

        record Node(BlockPos pos, int g, int f) {}

        PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingInt(n -> n.f));
        Map<BlockPos, Integer> gScore = new HashMap<>();
        Map<BlockPos, BlockPos> cameFrom = new HashMap<>();
        Set<BlockPos> closed = new HashSet<>();

        open.add(new Node(start, 0, heuristic(start, goal)));
        gScore.put(start, 0);

        BlockPos bestFallback = start;
        int bestH = heuristic(start, goal);
        int expanded = 0;

        int[][] dirs = {
                {1, 0}, {-1, 0}, {0, 1}, {0, -1},
                {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
        };

        while (!open.isEmpty() && expanded++ < maxNodes) {
            Node current = open.poll();
            BlockPos cur = current.pos;
            if (!closed.add(cur)) continue;

            int h = heuristic(cur, goal);
            if (h < bestH) {
                bestH = h;
                bestFallback = cur;
            }

            if (cur.distSqr(goal) <= 3) {
                return reconstruct(cameFrom, cur);
            }

            if (isClimbableBlock(client.level.getBlockState(cur)) || isClimbableBlock(client.level.getBlockState(cur.above()))) {
                for (int dy : new int[]{-1, 1}) {
                    BlockPos up = cur.above(dy);
                    if (!closed.contains(up) && isWalkable(client, up)) {
                        int tentativeG = gScore.getOrDefault(cur, Integer.MAX_VALUE) + 6;
                        if (tentativeG < gScore.getOrDefault(up, Integer.MAX_VALUE)) {
                            cameFrom.put(up, cur);
                            gScore.put(up, tentativeG);
                            open.add(new Node(up, tentativeG, tentativeG + heuristic(up, goal)));
                        }
                    }
                }
            }

            for (int[] d : dirs) {
                boolean diag = d[0] != 0 && d[1] != 0;
                for (int dy = -2; dy <= 2; dy++) {
                    if (diag && dy != 0) continue;
                    BlockPos next = cur.offset(d[0], dy, d[1]);
                    if (Math.abs(next.getX() - start.getX()) > maxRangeXZ
                            || Math.abs(next.getZ() - start.getZ()) > maxRangeXZ
                            || Math.abs(next.getY() - start.getY()) > maxRangeY) {
                        continue;
                    }
                    if (closed.contains(next)) continue;
                    if (diag && (!isPassableColumn(client, cur.offset(d[0], dy, 0))
                            || !isPassableColumn(client, cur.offset(0, dy, d[1])))) {
                        continue;
                    }
                    if (!isWalkable(client, next)) continue;

                    boolean usesLadder = isClimbableBlock(client.level.getBlockState(next));
                    int stepCost = (diag ? 14 : 10) + (dy != 0 ? (usesLadder ? 1 : 6) : 0);
                    int tentativeG = gScore.getOrDefault(cur, Integer.MAX_VALUE) + stepCost;
                    if (tentativeG < gScore.getOrDefault(next, Integer.MAX_VALUE)) {
                        cameFrom.put(next, cur);
                        gScore.put(next, tentativeG);
                        open.add(new Node(next, tentativeG, tentativeG + heuristic(next, goal)));
                    }
                }
            }
        }

        return bestFallback.equals(start) ? Collections.emptyList() : reconstruct(cameFrom, bestFallback);
    }

    private static boolean isPassableColumn(Minecraft client, BlockPos feet) {
        BlockState at = client.level.getBlockState(feet);
        BlockState head = client.level.getBlockState(feet.above());
        return !at.blocksMotion() && !head.blocksMotion() && !at.is(Blocks.LAVA) && !head.is(Blocks.LAVA);
    }

    private static boolean isWalkable(Minecraft client, BlockPos feet) {
        BlockState below = client.level.getBlockState(feet.below());
        BlockState at = client.level.getBlockState(feet);
        BlockState head = client.level.getBlockState(feet.above());

        if (at.is(Blocks.LAVA) || head.is(Blocks.LAVA) || below.is(Blocks.LAVA)) return false;
        boolean passable = (!at.blocksMotion() || isClimbableBlock(at)) && !head.blocksMotion();
        boolean supported = below.blocksMotion()
                || below.getBlock() instanceof SlabBlock
                || below.getBlock() instanceof StairBlock
                || below.getBlock() instanceof TrapDoorBlock
                || isClimbableBlock(at)
                || isClimbableBlock(below);
        return passable && supported;
    }

    private static int heuristic(BlockPos a, BlockPos b) {
        return (Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ())) * 10
                + Math.abs(a.getY() - b.getY()) * 14;
    }

    private static List<BlockPos> reconstruct(Map<BlockPos, BlockPos> cameFrom, BlockPos end) {
        List<BlockPos> path = new ArrayList<>();
        BlockPos cur = end;
        while (cameFrom.containsKey(cur)) {
            path.add(cur);
            cur = cameFrom.get(cur);
        }
        Collections.reverse(path);
        return path;
    }

    private static boolean canSprint(Player player) {
        if (player.isCrouching() || player.isUsingItem() || player.isInWater() || player.horizontalCollision) {
            return false;
        }
        if (player instanceof LocalPlayer localPlayer) {
            return localPlayer.getFoodData().getFoodLevel() > 6 || localPlayer.getAbilities().mayfly;
        }
        return true;
    }

    private static Integer readStandTimerSeconds(Minecraft client, BlockPos pos) {
        if (client.level == null) return null;
        AABB box = new AABB(pos).inflate(4.5, 6.0, 4.5);
        List<Entity> entities = client.level.getEntitiesOfClass(Entity.class, box);
        Integer best = null;
        for (Entity e : entities) {
            String text = extractEntityText(e);
            if (text == null || text.isBlank()) continue;
            Integer parsed = parseTimerSeconds(text);
            if (parsed != null && (best == null || parsed < best)) {
                best = parsed;
            }
        }
        return best;
    }

    private static Integer parseTimerSeconds(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.replaceAll("§.", "").trim();
        Matcher m1 = TIMER_MMSS.matcher(clean);
        if (m1.find()) {
            int min = Integer.parseInt(m1.group(1));
            int sec = Integer.parseInt(m1.group(2));
            return min * 60 + sec;
        }
        Matcher m2 = TIMER_SEC.matcher(clean);
        if (m2.find()) {
            return Integer.parseInt(m2.group(1));
        }
        return null;
    }

    private static void debugNearbyTimers(Minecraft client, BlockPos anchor) {
        if (client.level == null || client.player == null) return;
        AABB box = new AABB(anchor).inflate(8.0, 8.0, 8.0);
        List<Entity> entities = client.level.getEntitiesOfClass(Entity.class, box);
        if (entities.isEmpty()) {
            logChat(client, "Сущности рядом не найдены");
            return;
        }
        int shown = 0;
        for (Entity e : entities) {
            if (e == client.player) continue;
            String text = extractEntityText(e);
            logChat(client, e.getType().toShortString()
                    + " @" + e.blockPosition().toShortString()
                    + (text != null && !text.isBlank() ? " -> " + text : ""));
            if (++shown >= 12) break;
        }
    }

    private static String extractEntityText(Entity e) {
        if (e.getCustomName() != null) {
            return e.getCustomName().getString();
        }
        String className = e.getClass().getName();
        if (className.contains("TextDisplay")) {
            try {
                Method method = e.getClass().getMethod("getText");
                Object val = method.invoke(e);
                if (val instanceof Component comp) {
                    return comp.getString();
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static void lootQuick(Minecraft client, LocalPlayer player) {
        if (client.gameMode == null) return;
        AbstractContainerMenu menu = player.containerMenu;
        if (menu == null || menu == player.inventoryMenu) return;

        int containerSlots = Math.max(0, menu.slots.size() - 36);
        for (int i = 0; i < containerSlots; i++) {
            ItemStack stack = menu.slots.get(i).getItem();
            if (!stack.isEmpty()) {
                client.gameMode.handleInventoryMouseClick(menu.containerId, i, 0, ClickType.QUICK_MOVE, player);
            }
        }
        player.closeContainer();
    }

    private static void facePos(Player player, Vec3 pos) {
        Vec3 eye = player.getEyePosition(1.0F);
        double dx = pos.x - eye.x;
        double dy = pos.y - eye.y;
        double dz = pos.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = Mth.clamp((float) (-Math.toDegrees(Math.atan2(dy, Math.max(horiz, 1.0e-4)))), -80.0F, 80.0F);
        player.setYRot(yaw);
        player.setXRot(pitch);
    }

    private static void facePosSmooth(Player player, Vec3 pos, float maxStepDeg) {
        Vec3 eye = player.getEyePosition(1.0F);
        double dx = pos.x - eye.x;
        double dy = pos.y - eye.y;
        double dz = pos.z - eye.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float targetPitch = Mth.clamp((float) (-Math.toDegrees(Math.atan2(dy, Math.max(horiz, 1.0e-4)))), -80.0F, 80.0F);

        float yawDiff = Mth.wrapDegrees(targetYaw - player.getYRot());
        float pitchDiff = Mth.wrapDegrees(targetPitch - player.getXRot());
        player.setYRot(player.getYRot() + Mth.clamp(yawDiff, -maxStepDeg, maxStepDeg));
        player.setXRot(player.getXRot() + Mth.clamp(pitchDiff, -maxStepDeg, maxStepDeg));
    }

    private static void setBotMovement(Minecraft client, boolean forward, boolean sprint) {
        if (client.options == null) return;
        botControllingMovement = true;
        if (client.options.keyUp != null) {
            client.options.keyUp.setDown(forward);
        }
        if (client.options.keySprint != null) {
            client.options.keySprint.setDown(sprint);
        }
    }

    private static void releaseBotMovement(Minecraft client) {
        if (!botControllingMovement) return;
        botControllingMovement = false;
        if (client != null && client.options != null) {
            if (client.options.keyUp != null) client.options.keyUp.setDown(false);
            if (client.options.keyDown != null) client.options.keyDown.setDown(false);
            if (client.options.keyLeft != null) client.options.keyLeft.setDown(false);
            if (client.options.keyRight != null) client.options.keyRight.setDown(false);
            if (client.options.keySprint != null) client.options.keySprint.setDown(false);
            if (client.options.keyJump != null) client.options.keyJump.setDown(false);
        }
        if (client != null && client.player != null && client.player.isSprinting()) {
            client.player.setSprinting(false);
        }
    }

    private static void logChat(Minecraft client, String msg) {
        if (client.player != null) {
            client.player.displayClientMessage(Component.literal("[WardenBot] " + msg), false);
        }
    }

    private static Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("wardenbot.json");
    }

    private static void loadConfig() {
        try {
            Path path = configPath();
            if (!Files.exists(path)) return;
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            enabled = raw.contains("\"enabled\": true");
            Matcher countM = Pattern.compile("\"targetChestCount\"\\s*:\\s*(\\d+)").matcher(raw);
            if (countM.find()) {
                targetChestCount = Mth.clamp(Integer.parseInt(countM.group(1)), 3, 5);
            }
            Matcher safeM = Pattern.compile("\"safeZone\"\\s*:\\s*\"([^\"]+)\"").matcher(raw);
            if (safeM.find()) {
                BlockPos parsed = parsePos(safeM.group(1));
                if (parsed != null) safeZonePos = parsed;
            }
            chests.clear();
            int idx = raw.indexOf("\"chests\": [");
            if (idx >= 0) {
                int start = idx + "\"chests\": [".length();
                int end = raw.indexOf(']', start);
                if (end > start) {
                    for (String token : raw.substring(start, end).split(",")) {
                        BlockPos parsed = parsePos(token);
                        if (parsed != null) chests.add(parsed);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static BlockPos parsePos(String raw) {
        String clean = raw.replaceAll("[^0-9- ]", " ").trim();
        if (clean.isEmpty()) return null;
        String[] xyz = clean.split("\\s+");
        if (xyz.length != 3) return null;
        return new BlockPos(Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2]));
    }

    private static void saveConfig() {
        try {
            Path path = configPath();
            Files.createDirectories(path.getParent());
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"enabled\": ").append(enabled)
              .append(",\n  \"targetChestCount\": ").append(targetChestCount);
            if (safeZonePos != null) {
                sb.append(",\n  \"safeZone\": \"").append(safeZonePos.getX()).append(" ")
                  .append(safeZonePos.getY()).append(" ").append(safeZonePos.getZ()).append("\"");
            }
            sb.append(",\n  \"chests\": [");
            for (int i = 0; i < chests.size(); i++) {
                BlockPos p = chests.get(i);
                if (i > 0) sb.append(", ");
                sb.append("\"").append(p.getX()).append(" ").append(p.getY()).append(" ").append(p.getZ()).append("\"");
            }
            sb.append("]\n}\n");
            Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
        }
    }

    private static final class WardenScreen extends Screen {
        private WardenScreen() {
            super(Component.literal("WardenBot"));
        }

        @Override
        protected void init() {
            int w = 220;
            int left = (this.width - w) / 2;
            int top = (this.height - 150) / 2;

            addRenderableWidget(Button.builder(
                    Component.literal("Статус: " + (enabled ? "ON" : "OFF")), b -> {
                        enabled = !enabled;
                        if (enabled && Minecraft.getInstance().player != null) {
                            startNewCycle(Minecraft.getInstance().player);
                        }
                        saveConfig();
                        b.setMessage(Component.literal("Статус: " + (enabled ? "ON" : "OFF")));
                    }).bounds(left, top, w, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("Сундуков за цикл: " + targetChestCount), b -> {
                        targetChestCount++;
                        if (targetChestCount > 5) targetChestCount = 3;
                        saveConfig();
                        b.setMessage(Component.literal("Сундуков за цикл: " + targetChestCount));
                    }).bounds(left, top + 26, w, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("Задать Safe Zone"), b -> {
                        Minecraft mc = Minecraft.getInstance();
                        if (mc.player != null) {
                            safeZonePos = mc.player.blockPosition();
                            saveConfig();
                            logChat(mc, "Safe Zone: " + safeZonePos.toShortString());
                        }
                    }).bounds(left, top + 52, w, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("+ Сундук (" + chests.size() + ")"), b -> {
                        Minecraft mc = Minecraft.getInstance();
                        if (mc.player != null) {
                            BlockPos pos = findNearestChestOrFallback(mc, mc.player.blockPosition());
                            chests.add(pos);
                            saveConfig();
                            b.setMessage(Component.literal("+ Сундук (" + chests.size() + ")"));
                        }
                    }).bounds(left, top + 78, w, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("Очистить точки"), b -> {
                        chests.clear();
                        chestIndex = 0;
                        saveConfig();
                    }).bounds(left, top + 104, w, 20).build());
        }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
            g.fill(0, 0, this.width, this.height, 0x88000000);
            g.drawCenteredString(this.font,
                    String.format(Locale.ROOT, "State: %s | Loot: %d/%d | PvP: %ds",
                            state.name(), lootedInCycle, targetChestCount, pvpTicks / 20),
                    this.width / 2, this.height / 2 - 96, 0xFFFFFFFF);
            super.render(g, mouseX, mouseY, partialTick);
        }

        @Override
        public boolean keyPressed(KeyEvent event) {
            if (event.key() == GLFW.GLFW_KEY_ESCAPE || event.key() == GLFW.GLFW_KEY_U) {
                onClose();
                return true;
            }
            return super.keyPressed(event);
        }
    }
}
