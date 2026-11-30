package com.example.automlg;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.FluidFillable;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.fluid.Fluids;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

public class AutoMlg implements ClientModInitializer {
    private static final double MIN_FALL = 3.0;
    private static final int WINDOW = 40;             // tick lintasan yang disimulasikan
    private static final long MAX_RETURN_NANOS = 1_500_000_000L;
    private static final int PICKUP_TIMEOUT = 200;    // 10 detik
    private static final int PICKUP_RETRY = 4;
    private static final long MAX_LOCK_NANOS = 4_000_000_000L;

    private enum State { IDLE, ARMED, PLACED, RETURNING }

    private record Impact(BlockHitResult hit, int ticks, boolean wall, double distance) {}

    private static AutoMlg instance;
    private static boolean selfTurning;

    private final Config config = new Config();
    private boolean lockEngaged, userMoved;
    private long returnStart;
    private State state = State.IDLE;
    private ClientPlayerEntity owner;
    private int hotbarSlot;
    private int borrowedFrom = -1;   // slot inventory asal ember, -1 kalau dari hotbar
    private int oldSlot;
    private float oldYaw, oldPitch;
    private BlockPos waterPos;
    private int ticks, safeTicks, nextTry, misses;
    private boolean warned, turned, waiting, wallSave;
    private Vec3d aimPoint;          // target kamera
    private long aimDeadline;        // 0 = tidak mepet
    private long lockStart, lastFrame;

    @Override
    public void onInitializeClient() {
        instance = this;
        config.load();
        KeyBinding.Category category = KeyBinding.Category.create(Identifier.of("automlg", "main"));
        KeyBinding toggle = KeyBindingHelper.registerKeyBinding(
                new KeyBinding("key.automlg.toggle", GLFW.GLFW_KEY_J, category));
        KeyBinding openUi = KeyBindingHelper.registerKeyBinding(
                new KeyBinding("key.automlg.menu", GLFW.GLFW_KEY_F9, category));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            ClientPlayerEntity player = client.player;
            if (player == null || client.world == null || client.interactionManager == null) {
                reset();
                return;
            }
            // mati, respawn, atau pindah dunia: buang status lama
            if (state != State.IDLE && (player != owner || !player.isAlive())) reset();

            while (toggle.wasPressed()) {
                config.enabled = !config.enabled;
                config.save();
                message(player, "Auto MLG: " + (config.enabled ? "ON" : "OFF"));
            }
            // dimatikan di tengah MLG: langsung batal, mouse dilepas
            if (!config.enabled && (state == State.ARMED || state == State.PLACED)) {
                turned = false;
                finish(player);
            }
            while (openUi.wasPressed()) {
                client.setScreen(new AutoMlgScreen(config));
            }

            switch (state) {
                case IDLE -> tryArm(client, player);
                case ARMED -> aimAndPlace(client, player);
                case PLACED -> pickUp(client, player);
                case RETURNING -> {
                    if (!tryArm(client, player)) giveBack(client, player);
                }
            }
        });
    }

    private void reset() {
        state = State.IDLE;
        borrowedFrom = -1;
        owner = null;
    }

    // dipanggil mixin: true = gerakan mouse diabaikan
    public static boolean blocksLook(Object entity, double deltaX, double deltaY) {
        if (instance == null || selfTurning || entity != MinecraftClient.getInstance().player) return false;
        if (instance.locked()) return true;
        if (deltaX != 0 || deltaY != 0) instance.userMoved = true;
        return false;
    }

    private boolean locked() {
        return config.mouseLock && lockEngaged && state != State.IDLE && !waiting && System.nanoTime() - lockStart < MAX_LOCK_NANOS;
    }

    // kunci aktif begitu jaraknya masuk setting
    private void engageLock(double distance) {
        if (!lockEngaged && distance <= config.lockRange) {
            lockEngaged = true;
            lockStart = System.nanoTime();
        }
    }

    // dipanggil mixin setiap frame, supaya kamera mulus (bukan 20x per detik)
    public static void onFrame() {
        if (instance != null) instance.moveCamera();
    }

    private void moveCamera() {
        long now = System.nanoTime();
        double dt = Math.min((now - lastFrame) / 1e9, 0.1);
        lastFrame = now;
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;
        if (player == null || player != owner || state == State.IDLE
                || client.isPaused() || client.currentScreen != null) {
            return;
        }

        float targetYaw, targetPitch;
        if (aimPoint != null) {
            float[] angle = angles(player, aimPoint);
            targetYaw = angle[0];
            targetPitch = angle[1];
        } else if (state == State.RETURNING && config.restore && turned && !player.isGliding()) {
            targetYaw = oldYaw;
            targetPitch = oldPitch;
        } else {
            return;
        }

        float yawLeft = MathHelper.wrapDegrees(targetYaw - player.getYaw());
        float pitchLeft = targetPitch - player.getPitch();
        double left = Math.hypot(yawLeft, pitchLeft);
        if (left < 0.01) return;

        // ease-out: cepat di awal, melambat di akhir
        double max = config.speed * 120.0; // derajat per detik
        double velocity = Math.min(max, Math.max(max * 0.15, left * 12));
        // kalau waktunya mepet, dipercepat supaya tetap keburu
        if (aimDeadline != 0) {
            double timeLeft = Math.max((aimDeadline - now) / 1e9, dt);
            velocity = Math.max(velocity, left / timeLeft * 1.3);
        }
        double part = Math.min(1.0, velocity * dt / left);

        selfTurning = true;
        // sama seperti input mouse (1 unit = 0.15 derajat)
        player.changeLookDirection(yawLeft * part / 0.15, pitchLeft * part / 0.15);
        selfTurning = false;
        turned = true;
    }

    // Simulasikan lintasan dari beberapa titik badan, ambil benturan paling cepat
    private Impact predict(MinecraftClient client, ClientPlayerEntity player) {
        if (player.isCreative() || player.isSpectator() || player.getAbilities().flying
                || player.isOnGround() || player.isTouchingWater() || player.hasVehicle()
                || client.world.getRegistryKey() == World.NETHER) {
            return null;
        }
        boolean gliding = player.isGliding();
        if (gliding ? !config.elytra : !config.ground) return null;
        Vec3d velocity = player.getVelocity();
        if (!gliding && velocity.y > -0.4) return null;
        if (gliding && velocity.y > -0.5 && velocity.horizontalLength() < 0.5) return null;

        double half = player.getWidth() / 2 - 0.01;
        double y = player.getY() + (gliding ? player.getHeight() / 2 : 0.05);
        double[][] offsets = {{0, 0}, {-half, -half}, {-half, half}, {half, -half}, {half, half}};
        Impact best = null;
        for (double[] offset : offsets) {
            Vec3d pos = new Vec3d(player.getX() + offset[0], y, player.getZ() + offset[1]);
            Vec3d start = pos;
            Vec3d v = velocity;
            for (int t = 1; t <= WINDOW; t++) {
                Vec3d next = pos.add(v);
                BlockHitResult hit = client.world.raycast(new RaycastContext(pos, next,
                        RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.ANY, player));
                if (hit.getType() == HitResult.Type.BLOCK) {
                    // sudah ada air/lava di jalur tengah: tidak perlu naro
                    if (!client.world.getFluidState(hit.getBlockPos()).isEmpty()) {
                        if (offset[0] == 0) return null;
                        break;
                    }
                    Impact found = null;
                    if (hit.getSide() == Direction.UP) {
                        boolean hurts = gliding ? velocity.y <= -0.5
                                : player.fallDistance + player.getY() - hit.getPos().y > MIN_FALL;
                        if (hurts) found = new Impact(hit, t, false, start.distanceTo(hit.getPos()));
                    } else if (gliding) {
                        // tembok: air cuma berguna kalau bloknya tidak bisa di-waterlog
                        if (hit.getSide().getAxis() != Direction.Axis.Y && v.horizontalLength() >= 0.5
                                && !waterloggable(client, hit.getBlockPos())) {
                            found = new Impact(hit, t, true, start.distanceTo(hit.getPos()));
                        }
                    } else {
                        v = new Vec3d(0, v.y, 0); // jatuh sambil nyenggol dinding
                        continue;
                    }
                    if (found != null && (best == null || found.ticks() < best.ticks())) best = found;
                    break;
                }
                pos = next;
                if (!gliding) v = new Vec3d(v.x * 0.91, (v.y - 0.08) * 0.98, v.z * 0.91);
            }
        }
        return best;
    }

    private boolean waterloggable(MinecraftClient client, BlockPos pos) {
        return client.world.getBlockState(pos).getBlock() instanceof FluidFillable;
    }

    // blok tempat air akan muncul kalau permukaan ini diklik pakai ember
    private BlockPos waterCell(MinecraftClient client, BlockHitResult hit) {
        return waterloggable(client, hit.getBlockPos())
                ? hit.getBlockPos()
                : hit.getBlockPos().offset(hit.getSide());
    }

    // titik bidik di permukaan, dijauhkan sedikit dari pinggir blok
    private Vec3d facePoint(BlockHitResult hit) {
        BlockPos p = hit.getBlockPos();
        Vec3d at = hit.getPos();
        Direction side = hit.getSide();
        double x = side.getAxis() == Direction.Axis.X ? at.x - side.getOffsetX() * 0.01
                : MathHelper.clamp(at.x, p.getX() + 0.15, p.getX() + 0.85);
        double y = side.getAxis() == Direction.Axis.Y ? at.y - side.getOffsetY() * 0.01
                : MathHelper.clamp(at.y, p.getY() + 0.15, p.getY() + 0.85);
        double z = side.getAxis() == Direction.Axis.Z ? at.z - side.getOffsetZ() * 0.01
                : MathHelper.clamp(at.z, p.getZ() + 0.15, p.getZ() + 0.85);
        return new Vec3d(x, y, z);
    }

    private boolean tryArm(MinecraftClient client, ClientPlayerEntity player) {
        if (!config.enabled || borrowedFrom >= 0 || client.currentScreen != null
                || player.currentScreenHandler != player.playerScreenHandler) {
            return false;
        }
        Impact impact = predict(client, player);
        // kalau ngebut, jaraknya minimal 3 tick perjalanan supaya tidak telat
        if (impact == null || impact.distance()
                > Math.max(config.predictRange, player.getVelocity().length() * 3)) {
            return false;
        }

        int slot = find(player, Items.WATER_BUCKET, 0, 9);
        int from = -1;
        if (slot < 0) {
            if (!config.borrow) return false;
            from = find(player, Items.WATER_BUCKET, 9, 36);
            if (from < 0) return false;
            slot = emptyHotbarSlot(player);
        }

        // kalau lagi balikin kamera, pertahankan arah asli yang lama
        if (state != State.RETURNING) {
            oldYaw = player.getYaw();
            oldPitch = player.getPitch();
            turned = false;
        }
        oldSlot = player.getInventory().getSelectedSlot();
        hotbarSlot = slot;
        borrowedFrom = from;
        if (from >= 0) swap(client, player, from, slot);
        player.getInventory().setSelectedSlot(slot);

        owner = player;
        misses = 0;
        waiting = false;
        aimPoint = null;
        lockEngaged = false;
        state = State.ARMED;
        aimAndPlace(client, player);
        return true;
    }

    private void aimAndPlace(MinecraftClient client, ClientPlayerEntity player) {
        if (client.currentScreen != null || player.isOnGround() || player.isTouchingWater()
                || !player.getInventory().getStack(hotbarSlot).isOf(Items.WATER_BUCKET)) {
            finish(player);
            return;
        }
        Impact impact = predict(client, player);
        if (impact == null) {
            if (++misses > 5) finish(player);
            return;
        }
        misses = 0;
        engageLock(impact.distance());
        player.getInventory().setSelectedSlot(hotbarSlot);
        aimPoint = facePoint(impact.hit());
        // kamera harus sudah pas kira-kira 2 tick sebelum benturan
        aimDeadline = System.nanoTime() + Math.max(0, impact.ticks() - 2) * 50_000_000L;

        // klik hanya kalau kamera benar-benar sudah mengarah ke tempatnya
        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(player.getRotationVec(1.0f).multiply(player.getBlockInteractionRange()));
        BlockHitResult look = client.world.raycast(new RaycastContext(
                eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player));
        if (look.getType() != HitResult.Type.BLOCK) return;
        BlockPos cell = waterCell(client, look);
        BlockPos wanted = waterCell(client, impact.hit());
        // lantai berumput: airnya muncul satu blok di atas
        if (!cell.equals(wanted) && (impact.wall() || !cell.equals(wanted.up()))) return;

        client.interactionManager.interactItem(player, Hand.MAIN_HAND);
        // kalau gagal ditaro, dicoba lagi tick berikutnya
        if (!player.getInventory().getStack(hotbarSlot).isOf(Items.BUCKET)) return;

        waterPos = cell;
        wallSave = impact.wall();
        aimPoint = null;
        ticks = 0;
        safeTicks = 0;
        nextTry = 0;
        warned = false;
        state = State.PLACED;
        if (!config.pickup) finish(player);
    }

    private void pickUp(MinecraftClient client, ClientPlayerEntity player) {
        ticks++;
        engageLock(new Vec3d(player.getX(), player.getY(), player.getZ())
                .distanceTo(new Vec3d(waterPos.getX() + 0.5, waterPos.getY() + 0.5, waterPos.getZ() + 0.5)));
        ItemStack stack = player.getInventory().getStack(hotbarSlot);
        // sudah keambil, atau embernya dipindah pemain
        if (!stack.isOf(Items.BUCKET)) {
            finish(player);
            return;
        }
        boolean waterThere = client.world.getFluidState(waterPos).getFluid() == Fluids.WATER;
        if (ticks > PICKUP_TIMEOUT || !waterThere) {
            if (waterThere) {
                message(player, "Air belum keambil di " + waterPos.toShortString());
                borrowedFrom = -1; // biarkan ember di hotbar buat diambil manual
            }
            finish(player);
            return;
        }

        boolean safe = player.isOnGround() || player.isTouchingWater() || player.getVelocity().y > -0.1;
        // habis nahan tembok, tunggu sampai cukup pelan dulu
        if (wallSave && player.getVelocity().horizontalLength() > 0.3) safe = false;
        safeTicks = safe ? safeTicks + 1 : 0;
        if (safeTicks < 2 || client.currentScreen != null) return;

        Vec3d target = reachableWater(client, player);
        if (target == null) {
            waiting = true; // lepas mouse supaya bisa jalan balik ke air
            aimPoint = null;
            if (!warned && ticks > 20) {
                message(player, "Airnya kejauhan, deketin: " + waterPos.toShortString());
                warned = true;
            }
            return;
        }
        if (waiting) {
            waiting = false;
            lockStart = System.nanoTime();
        }
        player.getInventory().setSelectedSlot(hotbarSlot);
        if (aimPoint == null) aimDeadline = System.nanoTime() + 250_000_000L;
        aimPoint = target;

        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(player.getRotationVec(1.0f).multiply(player.getBlockInteractionRange()));
        BlockHitResult look = client.world.raycast(new RaycastContext(
                eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.SOURCE_ONLY, player));
        if (look.getType() == HitResult.Type.BLOCK && look.getBlockPos().equals(waterPos) && ticks >= nextTry) {
            client.interactionManager.interactItem(player, Hand.MAIN_HAND);
            nextTry = ticks + PICKUP_RETRY; // hasilnya dicek di tick berikutnya
        }
    }

    // Titik di air yang kelihatan dan masih dalam jangkauan, atau null
    private Vec3d reachableWater(MinecraftClient client, ClientPlayerEntity player) {
        Vec3d eye = player.getEyePos();
        for (double height : new double[] {0.5, 0.8, 0.2}) {
            Vec3d point = new Vec3d(waterPos.getX() + 0.5, waterPos.getY() + height, waterPos.getZ() + 0.5);
            Vec3d end = eye.add(point.subtract(eye).normalize().multiply(player.getBlockInteractionRange()));
            BlockHitResult hit = client.world.raycast(new RaycastContext(eye, end,
                    RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.SOURCE_ONLY, player));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(waterPos)) return point;
        }
        return null;
    }

    private void finish(ClientPlayerEntity player) {
        if (config.restore) player.getInventory().setSelectedSlot(oldSlot);
        returnStart = System.nanoTime();
        userMoved = false;
        aimPoint = null;
        aimDeadline = 0;
        waiting = false;
        state = State.RETURNING;
    }

    // Balikin ember ke slot asal, lalu tunggu kamera kembali ke arah semula
    private void giveBack(MinecraftClient client, ClientPlayerEntity player) {
        if (borrowedFrom >= 0 && config.restore) {
            if (player.currentScreenHandler != player.playerScreenHandler) return; // tunggu chest ditutup
            ItemStack stack = player.getInventory().getStack(hotbarSlot);
            if (stack.isOf(Items.WATER_BUCKET) || stack.isOf(Items.BUCKET)) {
                swap(client, player, borrowedFrom, hotbarSlot);
            }
        }
        borrowedFrom = -1;
        boolean back = Math.abs(MathHelper.wrapDegrees(oldYaw - player.getYaw())) < 0.5f
                && Math.abs(oldPitch - player.getPitch()) < 0.5f;
        if (!config.restore || !turned || back || player.isGliding() || (userMoved && !locked())
                || System.nanoTime() - returnStart > MAX_RETURN_NANOS) {
            state = State.IDLE;
        }
    }

    private float[] angles(ClientPlayerEntity player, Vec3d target) {
        Vec3d d = target.subtract(player.getEyePos()).normalize();
        // hampir tegak lurus: yaw nggak usah diputar
        float yaw = d.x * d.x + d.z * d.z < 0.0025
                ? player.getYaw()
                : (float) Math.toDegrees(Math.atan2(-d.x, d.z));
        float pitch = (float) Math.toDegrees(Math.asin(-d.y));
        return new float[] {yaw, pitch};
    }

    // tukar slot inventory (9-35) dengan slot hotbar (0-8)
    private void swap(MinecraftClient client, ClientPlayerEntity player, int inventorySlot, int hotbar) {
        client.interactionManager.clickSlot(player.playerScreenHandler.syncId,
                inventorySlot, hotbar, SlotActionType.SWAP, player);
    }

    private int emptyHotbarSlot(ClientPlayerEntity player) {
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getStack(i).isEmpty()) return i;
        }
        return player.getInventory().getSelectedSlot();
    }

    private int find(ClientPlayerEntity player, Item item, int from, int to) {
        for (int i = from; i < to; i++) {
            if (player.getInventory().getStack(i).isOf(item)) return i;
        }
        return -1;
    }

    private void message(ClientPlayerEntity player, String text) {
        player.sendMessage(Text.literal(text), true);
    }
}
