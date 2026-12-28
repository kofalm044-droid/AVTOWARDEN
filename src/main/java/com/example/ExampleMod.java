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
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ExampleMod implements ClientModInitializer {
    private enum State {
        IDLE,
        MOVE_TO_CHEST,
        LOOTING,
        MOVE_TO_SAFE_ZONE,
        WAIT_PVP,
        DONE
    }

    private static final Pattern TIMER_MMSS = Pattern.compile("\\b(\\d{1,2}):(\\d{2})\\b");
    private static final Pattern TIMER_SEC = Pattern.compile("\\b(\\d{1,3})\\s*(?:с|сек|s|sec)\\b", Pattern.CASE_INSENSITIVE);

    private static boolean initialized;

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
    private static int targetChestCount = 4; // 3-5 сундуков за цикл
    private static int lootedInCycle;
    private static int chestIndex;
    private static int pvpTicks;
    private static int lootCooldown;
    private static int stuckTicks;
    private static int strafeDir = 1;
    private static Vec3 lastPos = Vec3.ZERO;

    private static BlockPos safeZonePos = null;
    private static final List<BlockPos> chests = new ArrayList<>();
    private static final Set<BlockPos> lootedThisCycle = new HashSet<>();

    @Override
    public void onInitializeClient() {
        if (initialized) {
            return;
        }
        initialized = true;

        loadConfig();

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

        while (menuKey != null && menuKey.consumeClick()) {
            if (client.screen == null) {
                client.setScreen(new WardenScreen());
            }
        }

        if (client.player == null || client.level == null) {
            releaseBotMovement(client);
            return;
        }

        if (isJustPressed(addChestKey, 1)) {
            BlockPos pos = findNearestChestOrFallback(client, client.player.blockPosition());
            chests.add(pos);
            saveConfig();
            toast(client, "Добавлен сундук: " + pos.toShortString());
        }

        if (isJustPressed(scanTimerKey, 2)) {
            BlockPos anchor = chests.isEmpty() ? client.player.blockPosition() : chests.get(chestIndex % chests.size());
            debugNearbyTimers(client, anchor);
        }

        if (isJustPressed(safeZoneKey, 3)) {
            safeZonePos = client.player.blockPosition();
            saveConfig();
            toast(client, "Safe Zone сохранена: " + safeZonePos.toShortString());
        }

        if (isJustPressed(toggleKey, 0)) {
            enabled = !enabled;
            if (!enabled) {
                releaseBotMovement(client);
                state = State.IDLE;
            } else {
                startNewCycle(client.player);
            }
            saveConfig();
            toast(client, "WardenBot: " + (enabled ? "ON" : "OFF"));
        }

        if (!enabled || client.gameMode == null || client.screen instanceof WardenScreen) {
            releaseBotMovement(client);
            return;
        }

        tickBot(client, client.player);
    }

    private static void startNewCycle(Player player) {
        lootedInCycle = 0;
        lootedThisCycle.clear();
        pvpTicks = 0;
        stuckTicks = 0;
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
                state = State.DONE;
                enabled = false;
                saveConfig();
                toast(client, "30с прошло -> /home 1");
            }
            return;
        }

        if (state == State.MOVE_TO_SAFE_ZONE) {
            if (safeZonePos == null) {
                // Если Safe Zone не задана — отходим на 16 блоков от последнего сундука
                safeZonePos = player.blockPosition().offset(16, 0, 16);
            }
            Vec3 target = Vec3.atCenterOf(safeZonePos);
            if (player.distanceToSqr(target) > 2.5 * 2.5) {
                moveToward(client, player, target, 2.5);
                return;
            }
            releaseBotMovement(client);
            pvpTicks = 30 * 20;
            state = State.WAIT_PVP;
            toast(client, "В Safe Zone, ждём 30с до /home 1");
            return;
        }

        if (lootedInCycle >= targetChestCount) {
            releaseBotMovement(client);
            state = State.MOVE_TO_SAFE_ZONE;
            toast(client, "Залутано " + lootedInCycle + " сундуков -> уходим в Safe Zone");
            return;
        }

        BlockPos target = findNextChest(client, player);
        if (target == null) {
            releaseBotMovement(client);
            state = State.MOVE_TO_SAFE_ZONE;
            toast(client, "Сундуки не найдены -> уходим в Safe Zone");
            return;
        }

        Vec3 center = Vec3.atCenterOf(target);
        double distSq = player.distanceToSqr(center);

        if (distSq > 3.6 * 3.6) {
            state = State.MOVE_TO_CHEST;
            moveToward(client, player, center, 3.6);
            return;
        }

        releaseBotMovement(client);
        state = State.LOOTING;

        if (lootCooldown <= 0 && player instanceof LocalPlayer localPlayer) {
            facePos(localPlayer, center);
            BlockHitResult hit = new BlockHitResult(center, Direction.UP, target, false);
            client.gameMode.useItemOn(localPlayer, InteractionHand.MAIN_HAND, hit);
            lootQuick(client, localPlayer);
            lootedThisCycle.add(target);
            lootedInCycle++;
            lootCooldown = 14;
            chestIndex++;
            toast(client, "Сундук " + lootedInCycle + "/" + targetChestCount + " залутан");

            if (lootedInCycle >= targetChestCount) {
                state = State.MOVE_TO_SAFE_ZONE;
            } else {
                state = State.MOVE_TO_CHEST;
            }
        }
    }

    private static BlockPos findNextChest(Minecraft client, Player player) {
        if (!chests.isEmpty()) {
            int bestIdx = -1;
            int bestSeconds = Integer.MAX_VALUE;
            double bestDist = Double.MAX_VALUE;

            for (int i = 0; i < chests.size(); i++) {
                BlockPos pos = chests.get(i);
                if (lootedThisCycle.contains(pos)) continue;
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

        // Автопоиск ближайшего сундука в радиусе 24 блоков
        if (client.level == null) return null;
        BlockPos origin = player.blockPosition();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -24; dx <= 24; dx++) {
            for (int dy = -4; dy <= 4; dy++) {
                for (int dz = -24; dz <= 24; dz++) {
                    BlockPos p = origin.offset(dx, dy, dz);
                    if (lootedThisCycle.contains(p)) continue;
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
            for (int dx = -4; dx <= 4; dx++) {
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dz = -4; dz <= 4; dz++) {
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

    private static void moveToward(Minecraft client, Player player, Vec3 target, double stopRadius) {
        Vec3 diff = target.subtract(player.position());
        Vec3 horizDir = new Vec3(diff.x, 0, diff.z);
        if (horizDir.lengthSqr() > 1.0e-4) {
            Vec3 dir = horizDir.normalize();
            // Лёгкий обход препятствий при застревании
            if (stuckTicks > 14) {
                Vec3 side = new Vec3(-dir.z * strafeDir, 0, dir.x * strafeDir).scale(0.65);
                dir = dir.add(side).normalize();
            }
            Vec3 aimPoint = player.getEyePosition(1.0F).add(dir.scale(3.0));
            facePos(player, aimPoint);
        }

        boolean canSprint = canSprint(player);
        setBotMovement(client, true, canSprint);
        if (canSprint) {
            player.setSprinting(true);
        }

        if (player.position().distanceToSqr(lastPos) < 0.04) {
            stuckTicks++;
            if (stuckTicks > 6 && player.onGround()) {
                player.jumpFromGround();
            }
            if (stuckTicks == 24) {
                strafeDir = -strafeDir;
            }
            if (stuckTicks > 65 && state == State.MOVE_TO_CHEST && !chests.isEmpty()) {
                lootedThisCycle.add(chests.get(chestIndex % chests.size()));
                chestIndex++;
                stuckTicks = 0;
            }
        } else {
            stuckTicks = 0;
            lastPos = player.position();
        }

        if (player.distanceToSqr(target) <= stopRadius * stopRadius) {
            releaseBotMovement(client);
        }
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
        AABB box = new AABB(pos).inflate(2.5, 4.0, 2.5);
        List<ArmorStand> stands = client.level.getEntitiesOfClass(ArmorStand.class, box);
        Integer best = null;
        for (ArmorStand stand : stands) {
            Component custom = stand.getCustomName();
            if (custom == null) continue;
            Integer parsed = parseTimerSeconds(custom.getString());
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
        AABB box = new AABB(anchor).inflate(3.5, 4.5, 3.5);
        List<Entity> entities = client.level.getEntitiesOfClass(Entity.class, box,
                e -> e instanceof ArmorStand || e.hasCustomName());
        if (entities.isEmpty()) {
            client.player.displayClientMessage(Component.literal("[WardenBot] Стойки/имена рядом не найдены"), false);
            return;
        }
        for (Entity e : entities) {
            String name = e.getCustomName() != null ? e.getCustomName().getString() : "<no name>";
            client.player.displayClientMessage(Component.literal(
                    "[WardenBot] " + e.getType().toShortString() + ": " + name), false);
        }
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
            if (client.options.keyUp != null) {
                client.options.keyUp.setDown(false);
            }
            if (client.options.keySprint != null) {
                client.options.keySprint.setDown(false);
            }
        }
        if (client != null && client.player != null && client.player.isSprinting()) {
            client.player.setSprinting(false);
        }
    }

    private static void toast(Minecraft client, String msg) {
        if (client.player != null) {
            client.player.displayClientMessage(Component.literal("[WardenBot] " + msg), true);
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
                            toast(mc, "Safe Zone: " + safeZonePos.toShortString());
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
}package com.example;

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
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ExampleMod implements ClientModInitializer {
    private enum State {
        IDLE,
        MOVE_TO_CHEST,
        LOOTING,
        WAIT_PVP,
        DONE
    }

    private static final Pattern TIMER_MMSS = Pattern.compile("\\b(\\d{1,2}):(\\d{2})\\b");
    private static final Pattern TIMER_SEC = Pattern.compile("\\b(\\d{1,3})\\s*(?:с|сек|s|sec)\\b", Pattern.CASE_INSENSITIVE);

    private static boolean initialized;

    private static KeyMapping toggleKey;
    private static KeyMapping addChestKey;
    private static KeyMapping menuKey;
    private static KeyMapping scanTimerKey;

    private static boolean enabled;
    private static boolean botControllingMovement;
    private static boolean wasToggleDown;
    private static boolean wasAddChestDown;
    private static boolean wasScanDown;

    private static State state = State.IDLE;
    private static int chestIndex;
    private static int pvpTicks;
    private static int lootCooldown;
    private static int stuckTicks;
    private static Vec3 lastPos = Vec3.ZERO;

    private static final List<BlockPos> chests = new ArrayList<>();

    @Override
    public void onInitializeClient() {
        if (initialized) {
            return;
        }
        initialized = true;

        loadConfig();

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

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(Minecraft client) {
        if (pvpTicks > 0) pvpTicks--;
        if (lootCooldown > 0) lootCooldown--;

        while (menuKey != null && menuKey.consumeClick()) {
            if (client.screen == null) {
                client.setScreen(new WardenScreen());
            }
        }

        if (client.player == null || client.level == null) {
            releaseBotMovement(client);
            return;
        }

        if (isJustPressed(addChestKey, 1)) {
            BlockPos pos = client.player.blockPosition().below();
            chests.add(pos);
            saveConfig();
            toast(client, "Добавлен сундук: " + pos.toShortString());
        }

        if (isJustPressed(scanTimerKey, 2)) {
            BlockPos anchor = chests.isEmpty() ? client.player.blockPosition() : chests.get(chestIndex % chests.size());
            debugNearbyTimers(client, anchor);
        }

        if (isJustPressed(toggleKey, 0)) {
            enabled = !enabled;
            if (!enabled) {
                releaseBotMovement(client);
                state = State.IDLE;
            } else {
                state = State.IDLE;
                stuckTicks = 0;
                lastPos = client.player.position();
            }
            saveConfig();
            toast(client, "WardenBot: " + (enabled ? "ON" : "OFF"));
        }

        if (!enabled || client.gameMode == null || client.screen instanceof WardenScreen) {
            releaseBotMovement(client);
            return;
        }

        tickBot(client, client.player);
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
                state = State.DONE;
                enabled = false;
                saveConfig();
                toast(client, "PvP завершён -> /home 1");
            }
            return;
        }

        if (chests.isEmpty()) {
            releaseBotMovement(client);
            return;
        }

        int bestIdx = pickBestChestIndex(client, player);
        if (bestIdx >= 0) {
            chestIndex = bestIdx;
        }

        BlockPos target = chests.get(chestIndex % chests.size());
        Vec3 center = Vec3.atCenterOf(target);
        double distSq = player.distanceToSqr(center);

        if (distSq > 3.2 * 3.2) {
            state = State.MOVE_TO_CHEST;
            facePos(player, center);
            boolean canSprint = canSprint(player);
            setBotMovement(client, true, canSprint);
            if (canSprint) {
                player.setSprinting(true);
            }

            if (player.position().distanceToSqr(lastPos) < 0.04) {
                stuckTicks++;
                if (stuckTicks > 8 && player.onGround()) {
                    player.jumpFromGround();
                }
                if (stuckTicks > 50) {
                    chestIndex++;
                    stuckTicks = 0;
                }
            } else {
                stuckTicks = 0;
                lastPos = player.position();
            }
            return;
        }

        releaseBotMovement(client);
        state = State.LOOTING;

        if (lootCooldown <= 0 && player instanceof LocalPlayer localPlayer) {
            BlockHitResult hit = new BlockHitResult(center, Direction.UP, target, false);
            client.gameMode.useItemOn(localPlayer, InteractionHand.MAIN_HAND, hit);
            lootQuick(client, localPlayer);
            pvpTicks = 30 * 20;
            lootCooldown = 25;
            chestIndex++;
            state = State.WAIT_PVP;
            toast(client, "Сундук открыт, ждём 30с PvP");
        }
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

    private static int pickBestChestIndex(Minecraft client, Player player) {
        if (client.level == null || chests.isEmpty()) return -1;
        int bestIdx = -1;
        int bestSeconds = Integer.MAX_VALUE;
        double bestDist = Double.MAX_VALUE;

        for (int i = 0; i < chests.size(); i++) {
            BlockPos pos = chests.get(i);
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
        return bestIdx;
    }

    private static Integer readStandTimerSeconds(Minecraft client, BlockPos pos) {
        if (client.level == null) return null;
        AABB box = new AABB(pos).inflate(2.5, 4.0, 2.5);
        List<ArmorStand> stands = client.level.getEntitiesOfClass(ArmorStand.class, box);
        Integer best = null;
        for (ArmorStand stand : stands) {
            Component custom = stand.getCustomName();
            if (custom == null) continue;
            Integer parsed = parseTimerSeconds(custom.getString());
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
        AABB box = new AABB(anchor).inflate(3.5, 4.5, 3.5);
        List<Entity> entities = client.level.getEntitiesOfClass(Entity.class, box,
                e -> e instanceof ArmorStand || e.hasCustomName());
        if (entities.isEmpty()) {
            client.player.displayClientMessage(Component.literal("[WardenBot] Стойки/имена рядом не найдены"), false);
            return;
        }
        for (Entity e : entities) {
            String name = e.getCustomName() != null ? e.getCustomName().getString() : "<no name>";
            client.player.displayClientMessage(Component.literal(
                    "[WardenBot] " + e.getType().toShortString() + ": " + name), false);
        }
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
                break;
            }
        }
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
            if (client.options.keyUp != null) {
                client.options.keyUp.setDown(false);
            }
            if (client.options.keySprint != null) {
                client.options.keySprint.setDown(false);
            }
        }
        if (client != null && client.player != null && client.player.isSprinting()) {
            client.player.setSprinting(false);
        }
    }

    private static void toast(Minecraft client, String msg) {
        if (client.player != null) {
            client.player.displayClientMessage(Component.literal("[WardenBot] " + msg), true);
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
            chests.clear();
            int idx = raw.indexOf("\"chests\": [");
            if (idx >= 0) {
                int start = idx + "\"chests\": [".length();
                int end = raw.indexOf(']', start);
                if (end > start) {
                    for (String token : raw.substring(start, end).split(",")) {
                        String clean = token.replaceAll("[^0-9- ]", " ").trim();
                        if (clean.isEmpty()) continue;
                        String[] xyz = clean.split("\\s+");
                        if (xyz.length == 3) {
                            chests.add(new BlockPos(
                                    Integer.parseInt(xyz[0]),
                                    Integer.parseInt(xyz[1]),
                                    Integer.parseInt(xyz[2])));
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void saveConfig() {
        try {
            Path path = configPath();
            Files.createDirectories(path.getParent());
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"enabled\": ").append(enabled).append(",\n  \"chests\": [");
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
            int top = (this.height - 130) / 2;

            addRenderableWidget(Button.builder(
                    Component.literal("Статус: " + (enabled ? "ON" : "OFF")), b -> {
                        enabled = !enabled;
                        saveConfig();
                        b.setMessage(Component.literal("Статус: " + (enabled ? "ON" : "OFF")));
                    }).bounds(left, top, w, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("+ Сундук (" + chests.size() + ")"), b -> {
                        Minecraft mc = Minecraft.getInstance();
                        if (mc.player != null) {
                            chests.add(mc.player.blockPosition().below());
                            saveConfig();
                            b.setMessage(Component.literal("+ Сундук (" + chests.size() + ")"));
                        }
                    }).bounds(left, top + 26, w, 20).build());

            addRenderableWidget(Button.builder(
                    Component.literal("Очистить точки"), b -> {
                        chests.clear();
                        chestIndex = 0;
                        saveConfig();
                    }).bounds(left, top + 52, w, 20).build());
        }

        @Override
        public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
            g.fill(0, 0, this.width, this.height, 0x88000000);
            g.drawCenteredString(this.font,
                    String.format(Locale.ROOT, "State: %s | PvP: %ds", state.name(), pvpTicks / 20),
                    this.width / 2, this.height / 2 - 82, 0xFFFFFFFF);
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
