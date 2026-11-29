package com.example;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * ماد اختصاصی Quick Measure برای ماینکرفت 26.3 (فابریک)
 * اندازه‌گیری دقیق فاصله، ابعاد سه‌بعدی و پیدا کردن بلاک مرکز بین دو نقطه با کلید M
 */
@Environment(EnvType.CLIENT)
public class QuickMeasureClient implements ClientModInitializer {

    private static final String MOD_ID = "quickmeasure";
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("quickmeasure.properties");

    // تنظیمات ذخیره‌شونده (هماهنگ با منوی My Mod)
    private static volatile boolean modEnabled = true;
    private static volatile int maxRange = 128;

    // کلیدهای کنترلی ماد (قابل تغییر در بخش Controls -> Key Binds بازی)
    private static KeyMapping measureKey;
    private static KeyMapping clearKey;

    // مختصات نقاط انتخاب‌شده
    private static BlockPos point1 = null;
    private static BlockPos point2 = null;

    // کش خطوط متنی HUD برای جلوگیری از افت فریم (FPS)
    private static final List<Component> cachedHudLines = new ArrayList<>();
    private static int cachedHudWidth = 0;
    private static BlockPos lastPreviewPos = null;
    private static boolean lastLockedState = false;
    private static int tickCounter = 0;

    // ذرات رنگی سه‌بعدی برای نمایش نقاط و خط بین آن‌ها در محیط بازی
    private static final DustParticleOptions PARTICLE_START = new DustParticleOptions(0x22FF66, 1.35f);
    private static final DustParticleOptions PARTICLE_END = new DustParticleOptions(0xFF3B30, 1.35f);
    private static final DustParticleOptions PARTICLE_LINE = new DustParticleOptions(0xFFD60A, 0.95f);
    private static final DustParticleOptions PARTICLE_MID = new DustParticleOptions(0x00F5FF, 1.45f);

    @Override
    public void onInitializeClient() {
        loadConfig();

        // ۱. ثبت کلیدهای میانبر در تنظیمات Controls بازی
        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "main")
        );

        measureKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.quickmeasure.measure",
                InputConstants.KEY_M,
                category
        ));

        clearKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.quickmeasure.clear",
                InputConstants.UNKNOWN.getValue(),
                category
        ));

        // ۲. ثبت دستور کلاینتی /quickmeasure برای کنترل سریع و هماهنگی با My Mod
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommands.literal("quickmeasure")
                    .then(ClientCommands.literal("on").executes(ctx -> {
                        modEnabled = true;
                        saveConfig();
                        ctx.getSource().sendFeedback(Component.literal("ماد Quick Measure روشن شد (کلید M).")
                                .withStyle(ChatFormatting.GREEN));
                        return 1;
                    }))
                    .then(ClientCommands.literal("off").executes(ctx -> {
                        modEnabled = false;
                        clearMeasurement();
                        saveConfig();
                        ctx.getSource().sendFeedback(Component.literal("ماد Quick Measure خاموش شد.")
                                .withStyle(ChatFormatting.RED));
                        return 1;
                    }))
                    .then(ClientCommands.literal("clear").executes(ctx -> {
                        clearMeasurement();
                        ctx.getSource().sendFeedback(Component.literal("اندازه‌گیری پاک شد.")
                                .withStyle(ChatFormatting.YELLOW));
                        return 1;
                    }))
                    .then(ClientCommands.literal("range")
                            .then(ClientCommands.argument("blocks", IntegerArgumentType.integer(16, 512))
                                    .executes(ctx -> {
                                        maxRange = IntegerArgumentType.getInteger(ctx, "blocks");
                                        modEnabled = true;
                                        saveConfig();
                                        ctx.getSource().sendFeedback(Component.literal("برد اندازه‌گیری روی " + maxRange + " بلاک تنظیم شد.")
                                                .withStyle(ChatFormatting.AQUA));
                                        return 1;
                                    })))
                    .executes(ctx -> {
                        modEnabled = !modEnabled;
                        if (!modEnabled) {
                            clearMeasurement();
                        }
                        saveConfig();
                        ctx.getSource().sendFeedback(Component.literal(
                                        modEnabled ? "ماد Quick Measure روشن است." : "ماد Quick Measure خاموش شد.")
                                .withStyle(modEnabled ? ChatFormatting.GREEN : ChatFormatting.RED));
                        return 1;
                    }));
        });

        // ۳. ثبت لایه HUD روی صفحه بازی برای نمایش زنده ابعاد و فاصله
        HudElementRegistry.attachElementAfter(
                VanillaHudElements.HOTBAR,
                Identifier.fromNamespaceAndPath(MOD_ID, "hud"),
                QuickMeasureClient::extractHud
        );

        // ۴. پردازش کلید M، به‌روزرسانی اطلاعات HUD و نمایش خطوط راهنمای سه‌بعدی در هر تیک
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.level == null) {
                return;
            }

            // پاک کردن اندازه‌گیری با کلید اختصاصی Clear
            while (clearKey.consumeClick()) {
                if (point1 != null) {
                    clearMeasurement();
                    client.player.sendSystemMessage(Component.literal("[Quick Measure] اندازه‌گیری پاک شد.")
                            .withStyle(ChatFormatting.YELLOW));
                }
            }

            // ثبت نقطه اول، نقطه دوم یا پاک کردن با کلید M
            while (measureKey.consumeClick()) {
                if (!modEnabled) {
                    client.player.sendSystemMessage(Component.literal("[Quick Measure] ماد خاموش است! با /quickmeasure on روشنش کنید.")
                            .withStyle(ChatFormatting.RED));
                    continue;
                }

                // نگه داشتن Shift + M در هر لحظه اندازه‌گیری را پاک می‌کند
                if (client.player.isShiftKeyDown() && point1 != null) {
                    clearMeasurement();
                    client.player.sendSystemMessage(Component.literal("[Quick Measure] اندازه‌گیری پاک شد.")
                            .withStyle(ChatFormatting.YELLOW));
                    continue;
                }

                handleMeasurePress(client);
            }

            if (!modEnabled || point1 == null) {
                if (!cachedHudLines.isEmpty()) {
                    cachedHudLines.clear();
                    lastPreviewPos = null;
                }
                return;
            }

            // تعیین نقطه دوم (قفل‌شده یا بلاکی که الان به آن نگاه می‌کنی)
            BlockPos activeTarget = (point2 != null) ? point2 : getTargetedBlock(client, maxRange);
            if (activeTarget == null) {
                activeTarget = point1;
            }

            boolean isLocked = (point2 != null);
            if (!activeTarget.equals(lastPreviewPos) || isLocked != lastLockedState) {
                lastPreviewPos = activeTarget;
                lastLockedState = isLocked;
                rebuildHudCache(client, point1, activeTarget, isLocked);
            }

            // رسم ذرات رنگی سه‌بعدی دور بلاک‌ها و خط بین آن‌ها (هر ۴ تیک یک بار برای بهینه‌سازی کامل)
            tickCounter++;
            if (tickCounter % 4 == 0) {
                spawnVisualMarkers(client, point1, activeTarget);
            }
        });

        // ۵. پاکسازی نقاط هنگام خروج از دنیا
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clearMeasurement());
    }

    /**
     * منطق ۳ مرحله‌ای کلید M:
     * بار اول: ثبت نقطه شروع | بار دوم: ثبت نقطه پایان و نمایش گزارش کامل | بار سوم: پاک کردن
     */
    private static void handleMeasurePress(Minecraft client) {
        if (point1 == null) {
            BlockPos target = getTargetedBlock(client, maxRange);
            if (target == null) {
                client.player.sendSystemMessage(Component.literal("[Quick Measure] به یک بلاک نگاه کنید و M را بزنید.")
                        .withStyle(ChatFormatting.RED));
                return;
            }
            point1 = target;
            point2 = null;
            lastPreviewPos = null;
            client.player.sendSystemMessage(
                    Component.literal("✔ [نقطه ۱ ثبت شد] ").withStyle(ChatFormatting.GREEN, ChatFormatting.BOLD)
                            .append(Component.literal(formatPos(point1) + " — به بلاک دوم نگاه کنید و M را بزنید.")
                                    .withStyle(ChatFormatting.WHITE))
            );
        } else if (point2 == null) {
            BlockPos target = getTargetedBlock(client, maxRange);
            if (target == null) {
                client.player.sendSystemMessage(Component.literal("[Quick Measure] بلاکی در محدوده دید نیست.")
                        .withStyle(ChatFormatting.RED));
                return;
            }
            point2 = target;
            lastPreviewPos = null;
            sendFullSummaryToChat(client, point1, point2);
        } else {
            clearMeasurement();
            client.player.sendSystemMessage(Component.literal("✖ [Quick Measure] اندازه‌گیری قبلی پاک شد.")
                    .withStyle(ChatFormatting.YELLOW));
        }
    }

    /**
     * ارسال گزارش کامل ابعاد، فاصله و نقطه وسط در چت هنگام ثبت نقطه دوم
     */
    private static void sendFullSummaryToChat(Minecraft client, BlockPos p1, BlockPos p2) {
        int sizeX = Math.abs(p2.getX() - p1.getX()) + 1;
        int sizeY = Math.abs(p2.getY() - p1.getY()) + 1;
        int sizeZ = Math.abs(p2.getZ() - p1.getZ()) + 1;
        long totalBlocks = (long) sizeX * sizeY * sizeZ;

        double dx = p2.getX() - p1.getX();
        double dy = p2.getY() - p1.getY();
        double dz = p2.getZ() - p1.getZ();
        double straightDist = Math.sqrt(dx * dx + dy * dy + dz * dz);

        int midX = (p1.getX() + p2.getX()) / 2;
        int midY = (p1.getY() + p2.getY()) / 2;
        int midZ = (p1.getZ() + p2.getZ()) / 2;

        client.player.sendSystemMessage(Component.literal("══════ Quick Measure ══════").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
        client.player.sendSystemMessage(Component.literal(" • شروع: ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(formatPos(p1)).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("  |  پایان: ").withStyle(ChatFormatting.RED))
                .append(Component.literal(formatPos(p2)).withStyle(ChatFormatting.WHITE)));
        client.player.sendSystemMessage(Component.literal(" • ابعاد (X × Y × Z): ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(sizeX + " × " + sizeY + " × " + sizeZ + " بلاک (حجم: " + totalBlocks + ")")
                        .withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)));
        client.player.sendSystemMessage(Component.literal(" • فاصله مستقیم: ").withStyle(ChatFormatting.YELLOW)
                .append(Component.literal(String.format(Locale.ROOT, "%.2f بلاک", straightDist))
                        .withStyle(ChatFormatting.WHITE)));
        client.player.sendSystemMessage(Component.literal(" • بلاک دقیق وسط (Midpoint): ").withStyle(ChatFormatting.LIGHT_PURPLE)
                .append(Component.literal(midX + ", " + midY + ", " + midZ)
                        .withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)));
    }

    /**
     * ساخت و کش کردن خطوط نمایشی روی صفحه (HUD)
     */
    private static void rebuildHudCache(Minecraft client, BlockPos p1, BlockPos p2, boolean locked) {
        cachedHudLines.clear();

        int sizeX = Math.abs(p2.getX() - p1.getX()) + 1;
        int sizeY = Math.abs(p2.getY() - p1.getY()) + 1;
        int sizeZ = Math.abs(p2.getZ() - p1.getZ()) + 1;

        double dx = p2.getX() - p1.getX();
        double dy = p2.getY() - p1.getY();
        double dz = p2.getZ() - p1.getZ();
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);

        int midX = (p1.getX() + p2.getX()) / 2;
        int midY = (p1.getY() + p2.getY()) / 2;
        int midZ = (p1.getZ() + p2.getZ()) / 2;

        Component header = locked
                ? Component.literal("★ Quick Measure (قفل‌شده - M برای پاک کردن)").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD)
                : Component.literal("★ Quick Measure (زنده - M برای ثبت نقطه ۲)").withStyle(ChatFormatting.AQUA, ChatFormatting.BOLD);

        cachedHudLines.add(header);
        cachedHudLines.add(Component.literal("شروع: ").withStyle(ChatFormatting.GREEN)
                .append(Component.literal(formatPos(p1)).withStyle(ChatFormatting.WHITE))
                .append(Component.literal("  |  هدف: ").withStyle(ChatFormatting.RED))
                .append(Component.literal(formatPos(p2)).withStyle(ChatFormatting.WHITE)));
        cachedHudLines.add(Component.literal("ابعاد: ").withStyle(ChatFormatting.YELLOW)
                .append(Component.literal(sizeX + " × " + sizeY + " × " + sizeZ + " بلاک").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD))
                .append(Component.literal(String.format(Locale.ROOT, "  (فاصله: %.1f)", dist)).withStyle(ChatFormatting.GRAY)));
        cachedHudLines.add(Component.literal("مرکز (Midpoint): ").withStyle(ChatFormatting.LIGHT_PURPLE)
                .append(Component.literal(midX + ", " + midY + ", " + midZ).withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)));

        int maxW = 0;
        for (Component line : cachedHudLines) {
            int w = client.font.width(line);
            if (w > maxW) {
                maxW = w;
            }
        }
        cachedHudWidth = maxW;
    }

    /**
     * رسم کادر نیمه‌شفاف و اطلاعات اندازه‌گیری در گوشه بالا-چپ صفحه
     */
    private static void extractHud(GuiGraphicsExtractor graphics, DeltaTracker delta) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null || cachedHudLines.isEmpty()) {
            return;
        }
        if (mc.gui != null && mc.gui.hud != null && mc.gui.hud.isHidden()) {
            return;
        }

        int pad = 6;
        int lineHeight = 11;
        int boxX = 8;
        int boxY = 8;
        int boxW = cachedHudWidth + pad * 2;
        int boxH = cachedHudLines.size() * lineHeight + pad * 2 - 2;

        // پس‌زمینه تیره نیمه‌شفاف و نوار طلایی سمت چپ
        graphics.fill(boxX, boxY, boxX + boxW, boxY + boxH, 0xB810141C);
        graphics.fill(boxX, boxY, boxX + 2, boxY + boxH, 0xFFFFD60A);

        int textY = boxY + pad;
        for (Component line : cachedHudLines) {
            graphics.text(mc.font, line, boxX + pad + 2, textY, 0xFFFFFFFF);
            textY += lineHeight;
        }
    }

    /**
     * نمایش نشانگرهای سه‌بعدی در محیط دنیا با ذرات رنگی (کاملاً سازگار با شیدرها و Sodium)
     */
    private static void spawnVisualMarkers(Minecraft client, BlockPos p1, BlockPos p2) {
        if (client.level == null) {
            return;
        }

        // کادر سبز دور بلاک اول و کادر قرمز دور بلاک دوم
        spawnBlockOutlineParticles(client, p1, PARTICLE_START);
        if (!p2.equals(p1)) {
            spawnBlockOutlineParticles(client, p2, PARTICLE_END);
        }

        // رسم خط نقطه‌چین طلایی بین مرکز بلاک اول و مرکز بلاک دوم
        double x1 = p1.getX() + 0.5;
        double y1 = p1.getY() + 0.5;
        double z1 = p1.getZ() + 0.5;
        double x2 = p2.getX() + 0.5;
        double y2 = p2.getY() + 0.5;
        double z2 = p2.getZ() + 0.5;

        double dist = Math.sqrt((x2 - x1) * (x2 - x1) + (y2 - y1) * (y2 - y1) + (z2 - z1) * (z2 - z1));
        int steps = Math.min(80, Math.max(1, (int) (dist * 2.5)));

        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            client.level.addParticle(
                    PARTICLE_LINE,
                    x1 + (x2 - x1) * t,
                    y1 + (y2 - y1) * t,
                    z1 + (z2 - z1) * t,
                    0.0, 0.0, 0.0
            );
        }

        // علامت فیروزه‌ای درخشان روی بلاک دقیق وسط (Midpoint)
        if (dist >= 2.0) {
            BlockPos midPos = new BlockPos(
                    (p1.getX() + p2.getX()) / 2,
                    (p1.getY() + p2.getY()) / 2,
                    (p1.getZ() + p2.getZ()) / 2
            );
            spawnBlockOutlineParticles(client, midPos, PARTICLE_MID);
        }
    }

    /**
     * رسم ذرات رنگی روی ۸ گوشه و مراکز ۶ وجه یک بلاک
     */
    private static void spawnBlockOutlineParticles(Minecraft client, BlockPos pos, DustParticleOptions particle) {
        if (client.level == null) {
            return;
        }
        double minX = pos.getX() - 0.03;
        double minY = pos.getY() - 0.03;
        double minZ = pos.getZ() - 0.03;
        double maxX = pos.getX() + 1.03;
        double maxY = pos.getY() + 1.03;
        double maxZ = pos.getZ() + 1.03;

        double[] xs = {minX, maxX};
        double[] ys = {minY, maxY};
        double[] zs = {minZ, maxZ};

        for (double x : xs) {
            for (double y : ys) {
                for (double z : zs) {
                    client.level.addParticle(particle, x, y, z, 0.0, 0.0, 0.0);
                }
            }
        }
    }

    /**
     * پیدا کردن بلاکی که نشانه وسط صفحه (Crosshair) روی آن قرار دارد
     */
    private static BlockPos getTargetedBlock(Minecraft client, double range) {
        if (client.player == null) {
            return null;
        }
        HitResult hit = client.player.pick(range, 0.0f, false);
        if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK) {
            return blockHit.getBlockPos();
        }
        return null;
    }

    private static void clearMeasurement() {
        point1 = null;
        point2 = null;
        lastPreviewPos = null;
        cachedHudLines.clear();
    }

    private static String formatPos(BlockPos pos) {
        return pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private static void loadConfig() {
        try {
            if (Files.exists(CONFIG_PATH)) {
                Properties props = new Properties();
                try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
                    props.load(in);
                }
                modEnabled = Boolean.parseBoolean(props.getProperty("enabled", "true"));
                int loadedRange = Integer.parseInt(props.getProperty("range", "128"));
                maxRange = Math.max(16, Math.min(512, loadedRange));
            } else {
                saveConfig();
            }
        } catch (Exception ignored) {
        }
    }

    private static void saveConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Properties props = new Properties();
            props.setProperty("enabled", Boolean.toString(modEnabled));
            props.setProperty("range", Integer.toString(maxRange));
            props.setProperty("range.label", "برد اندازه‌گیری");
            props.setProperty("range.steps", "32,64,128,256,512");
            try (OutputStream out = Files.newOutputStream(CONFIG_PATH)) {
                props.store(out, "Quick Measure Configuration");
            }
        } catch (Exception ignored) {
        }
    }
}