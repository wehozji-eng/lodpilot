package lodpilot;

import java.util.*;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.vehicle.AbstractBoat;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

/**
 * LodPilot – autopilot lodówek (ice boats).
 * Y = start/stop. Jedzie max prędkością, gładkie zakręty, omija przeszkody,
 * po kolizji cofa i jedzie dalej. HUD w lewym górnym rogu.
 */
public class LodPilot implements ClientModInitializer {

    private static final int RANGE = 96;
    private static final int MAX_NODES = 2800;
    private static final int HORIZON = 48;
    private static final int[] SWITCH_AT = { 3, 8, 16, 26, 36 };
    private static final double[] LX = { -1, -1, 1, 1, 0, 0, -1, 1 };
    private static final double[] LZ = { -1, 1, -1, 1, -1, 1, 0, 0 };

    private KeyMapping toggleKey;
    private boolean active;
    private int[] goal;                 // null = przed siebie
    private double maxSpeed = 80;       // bloki/s
    private double safety = 0.68;       // ciaśniej – szybsze zakręty / wyprzedzanie
    private List<Node> path = List.of();
    private int ticks;
    private float lastYaw;
    private double lineY;
    private float course;
    private int stuck, reverse;
    private final Long2ByteOpenHashMap terrain = new Long2ByteOpenHashMap();
    private final Long2ByteOpenHashMap penaltyCache = new Long2ByteOpenHashMap();
    private int cacheY = Integer.MIN_VALUE, cacheAge;
    private boolean showLine = true;
    private Search search;
    private final Map<Integer, double[]> others = new HashMap<>();
    private double[][] obstacles = new double[0][];
    private int lastS;
    private boolean lastUp = true;
    private int offBoat;

    // trasa
    private List<Node> routeFor = List.of();
    private double[] rx = new double[0], rz = new double[0], rs = new double[0];

    // HUD – aktualny stan klawiszy i telemetria
    private boolean hudUp, hudDown, hudLeft, hudRight;
    private float hudAngle;             // kąt wejścia (toAim)
    private double hudSpeed;            // bloki/s
    private String hudStatus = "OFF";

    private record Node(int x, int z, double cost, double priority, Node parent, double len) {
        Node(int x, int z, double cost, double priority, Node parent) {
            this(x, z, cost, priority, parent, 0);
        }
    }

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
                "key.lodpilot.toggle", GLFW.GLFW_KEY_Y, "key.categories.misc"));

        ClientSendMessageEvents.ALLOW_CHAT.register(msg -> {
            if (!msg.startsWith("#")) return true;
            command(msg.substring(1).trim().split("\\s+"));
            return false;
        });
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(this::draw);
        HudRenderCallback.EVENT.register((ctx, tickCounter) -> drawHud(ctx));
    }

    private void command(String[] a) {
        Minecraft mc = Minecraft.getInstance();
        try {
            switch (a[0]) {
                case "lod" -> { goal = null; start("Jadę przed siebie."); }
                case "goto" -> {
                    goal = new int[]{ Integer.parseInt(a[1]), Integer.parseInt(a[2]) };
                    start("Cel: " + goal[0] + ", " + goal[1]);
                }
                case "speed" -> { maxSpeed = Double.parseDouble(a[1]); say("Limit: " + maxSpeed + " b/s"); }
                case "zapas" -> { safety = Double.parseDouble(a[1]); say("Zapas: " + safety); }
                case "linia" -> { showLine = !showLine; say("Linia: " + (showLine ? "ON" : "OFF")); }
                case "stop" -> stop(mc, "Stop.");
                default -> say("#lod  #goto x z  #speed n  #zapas n  #linia  #stop");
            }
        } catch (RuntimeException e) {
            say("Zła komenda.");
        }
    }

    private void start(String text) {
        active = true;
        resetRun();
        hudStatus = "ON";
        say(text);
    }

    private void resetRun() {
        path = List.of();
        ticks = 0;
        stuck = 0;
        reverse = 0;
        search = null;
        offBoat = 0;
        lastS = 0;
        lastUp = true;
        routeFor = List.of();
        rx = new double[0];
        rz = new double[0];
        rs = new double[0];
    }

    private void say(String s) {
        var p = Minecraft.getInstance().player;
        if (p != null) p.displayClientMessage(Component.literal("§b[LodPilot] §f" + s), false);
    }

    private void keys(Minecraft mc, boolean up, boolean down, boolean left, boolean right) {
        mc.options.keyUp.setDown(up);
        mc.options.keyDown.setDown(down);
        mc.options.keyLeft.setDown(left);
        mc.options.keyRight.setDown(right);
        hudUp = up;
        hudDown = down;
        hudLeft = left;
        hudRight = right;
    }

    private void stop(Minecraft mc, String why) {
        active = false;
        path = List.of();
        keys(mc, false, false, false, false);
        hudStatus = "OFF";
        hudAngle = 0;
        hudSpeed = 0;
        say(why);
    }

    private void tick(Minecraft mc) {
        // toggle Y
        while (toggleKey.consumeClick()) {
            if (active) {
                stop(mc, "Wyłączony.");
            } else if (mc.player != null && mc.player.getVehicle() instanceof AbstractBoat) {
                goal = null;
                start("Włączony – jadę przed siebie.");
            } else {
                say("Najpierw wsiądź do łódki.");
            }
        }

        if (!active) return;
        if (mc.player == null || mc.level == null) return;

        if (!(mc.player.getVehicle() instanceof AbstractBoat boat)) {
            keys(mc, false, false, false, false);
            if (++offBoat > 80) stop(mc, "Wysiadłeś – wyłączony.");
            return;
        }
        if (offBoat > 0) { offBoat = 0; resetRun(); }

        try {
            drive(mc, boat);
        } catch (RuntimeException e) {
            // nie wyłączaj – jedź dalej
        }
    }

    private void drive(Minecraft mc, AbstractBoat boat) {
        Vec3 pos = boat.position();
        float yaw = boat.getYRot();
        Vec3 vel = boat.getDeltaMovement();
        double v = vel.horizontalDistance();
        hudSpeed = v * 20.0; // bloki/s

        float turnRate = ticks == 0 ? 0 : Mth.wrapDegrees(yaw - lastYaw);
        lastYaw = yaw;

        if (goal != null) {
            double gd = Math.hypot(goal[0] + 0.5 - pos.x, goal[1] + 0.5 - pos.z);
            if (gd < 3.5) { stop(mc, "Dojechałem."); return; }
        }

        int iceY = findIceY(mc, pos);
        if (ticks == 0) {
            course = v > 0.03
                    ? (float) Math.toDegrees(Math.atan2(-vel.x, vel.z))
                    : mc.player.getYRot();
        }
        if (iceY != cacheY || ++cacheAge > 160) {
            terrain.clear();
            penaltyCache.clear();
            cacheY = iceY;
            cacheAge = 0;
        }

        // --- reverse po kolizji – nie wyłącza moda, próbuje dalej ---
        if (reverse > 0) {
            ticks++;
            if (--reverse == 0) {
                path = List.of();
                search = null;
            }
            boolean toLeft = Mth.wrapDegrees(course - yaw) < 0;
            keys(mc, false, true, toLeft && turnRate > -5, !toLeft && turnRate < 5);
            hudStatus = "REVERSE";
            hudAngle = Mth.wrapDegrees(course - yaw);
            return;
        }

        boolean touched = !mc.level.getEntities(boat, boat.getBoundingBox().inflate(1.4),
                e -> e != mc.player && (e instanceof AbstractBoat
                        || e instanceof net.minecraft.world.entity.player.Player)).isEmpty();

        stuck = (v < 0.04 && ticks > 40 && Math.abs(turnRate) < 0.8) ? stuck + 1 : 0;
        if (stuck > (touched ? 35 : 14)) {
            stuck = 0;
            reverse = 24;
            hudStatus = "STUCK→REV";
            return;
        }

        // poza lodem – szukaj najbliższego lodu
        if (!free(mc, terrain, Mth.floor(pos.x), Mth.floor(pos.z), iceY)) {
            ticks++;
            int bx = 0, bz = 0;
            double bd = Double.MAX_VALUE;
            for (int r = 1; r <= 10 && bd == Double.MAX_VALUE; r++) {
                for (int ox = -r; ox <= r; ox++) for (int oz = -r; oz <= r; oz++) {
                    if (Math.max(Math.abs(ox), Math.abs(oz)) != r) continue;
                    int qx = Mth.floor(pos.x) + ox, qz = Mth.floor(pos.z) + oz;
                    if (!free(mc, terrain, qx, qz, iceY)) continue;
                    double d = Math.hypot(qx + 0.5 - pos.x, qz + 0.5 - pos.z);
                    if (d < bd) { bd = d; bx = qx; bz = qz; }
                }
            }
            if (bd < Double.MAX_VALUE) {
                double toIce = Mth.wrapDegrees((float) Math.toDegrees(
                        Math.atan2(-(bx + 0.5 - pos.x), bz + 0.5 - pos.z)) - yaw);
                keys(mc, Math.abs(toIce) < 55 && v < 0.7, false,
                        toIce < -3 && turnRate > -9, toIce > 3 && turnRate < 9);
                hudStatus = "→ICE";
                hudAngle = (float) toIce;
                return;
            }
        }

        // pathfinding – replan co ~1.5 s lub gdy brak trasy
        boolean needReplan = path.size() < 3 || ticks % 30 == 0;
        if (search == null && needReplan) search = new Search(pos, course, iceY);
        ticks++;
        if (search != null && search.step(mc, 700)) {
            List<Node> cand = search.build();
            search = null;
            if (cand.size() >= 3) {
                Node a = cand.get(Math.min(3, cand.size() - 1));
                double ndx = a.x + 0.5 - pos.x, ndz = a.z + 0.5 - pos.z;
                double fwd = -Math.sin(Math.toRadians(course)) * ndx
                        + Math.cos(Math.toRadians(course)) * ndz;
                if (fwd > -1.5 || path.size() < 3) path = cand;
            }
        }

        if (path.size() < 3 && ticks < 25) {
            keys(mc, false, false, false, false);
            hudStatus = "PLAN...";
            return;
        }

        if (path.size() < 3) {
            // fallback: prosto przed siebie
            int x0 = Mth.floor(pos.x), z0 = Mth.floor(pos.z);
            double cx = -Math.sin(Math.toRadians(course)), cz = Math.cos(Math.toRadians(course));
            path = List.of(
                    new Node(x0, z0, 0, 0, null),
                    new Node(Mth.floor(pos.x + cx * 10), Mth.floor(pos.z + cz * 10), 0, 0, null),
                    new Node(Mth.floor(pos.x + cx * 20), Mth.floor(pos.z + cz * 20), 0, 0, null));
        }

        if (routeFor != path) { buildRoute(); routeFor = path; }
        if (rx.length < 2) { keys(mc, true, false, false, false); return; }

        // nearest with progress preference
        int near = 0;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < rx.length; i++) {
            double d = Math.hypot(rx[i] - pos.x, rz[i] - pos.z);
            if (d < bestD - 0.4 || (Math.abs(d - bestD) < 0.7 && rs[i] > rs[near])) {
                bestD = d;
                near = i;
            }
        }

        // dłuższy lookahead = zakręt widziany wcześniej → można trzymać gaz
        double lookDist = Math.max(16.0, 22.0 + v * 42.0);
        double aimX = rx[Math.min(near + 1, rx.length - 1)];
        double aimZ = rz[Math.min(near + 1, rz.length - 1)];
        double acc = 0;
        for (int i = near; i < rx.length - 1; i++) {
            double seg = Math.hypot(rx[i + 1] - rx[i], rz[i + 1] - rz[i]);
            if (acc + seg >= lookDist) {
                double f = (lookDist - acc) / Math.max(0.001, seg);
                aimX = rx[i] + f * (rx[i + 1] - rx[i]);
                aimZ = rz[i] + f * (rz[i + 1] - rz[i]);
                break;
            }
            acc += seg;
            aimX = rx[i + 1];
            aimZ = rz[i + 1];
        }

        double aimYaw = Math.toDegrees(Math.atan2(-(aimX - pos.x), aimZ - pos.z));
        float delta = Mth.wrapDegrees((float) aimYaw - course);
        // szybsza reakcja kursu – agresywniejsze wejście w zakręt przy high speed
        float maxTurn = Math.abs(delta) > 100 ? 2.2f
                : Math.abs(delta) > 55 ? 4.0f
                : Math.abs(delta) > 25 ? 6.0f : 8.0f;
        course += Mth.clamp(delta, -maxTurn, maxTurn);

        updateObstacles(mc, boat);

        // aktywne wyprzedzanie + omijanie graczy z przodu / z boku
        double fx = -Math.sin(Math.toRadians(course));
        double fz = Math.cos(Math.toRadians(course));
        double bestPassScore = 0;
        float passBias = 0;
        for (double[] o : obstacles) {
            // predykcja pozycji przeciwnika
            double ox = o[0] + o[2] * 6, oz = o[1] + o[3] * 6;
            double dx = ox - pos.x, dz = oz - pos.z;
            double ahead = dx * fx + dz * fz;
            double side = -dx * fz + dz * fx; // + = prawo
            double dist = Math.hypot(dx, dz);
            if (ahead > -2 && ahead < 28 && dist < 22) {
                // im bliżej i bardziej z przodu – tym mocniejszy zjazd na bok
                double urgency = (1.0 - dist / 22.0) * (ahead > 0 ? 1.3 : 0.7);
                float dir = side >= 0 ? -1f : 1f; // na przeciwną stronę od niego
                float bias = (float) (dir * 14.0 * urgency);
                if (urgency > bestPassScore) {
                    bestPassScore = urgency;
                    passBias = bias;
                }
            }
        }
        if (bestPassScore > 0.15) {
            course += Mth.clamp(passBias, -7f, 7f);
            hudStatus = "PASS";
        }

        float toAim = Mth.wrapDegrees((float) aimYaw - yaw);
        // przy wyprzedzaniu lekko koryguj toAim o passBias
        if (bestPassScore > 0.15) {
            toAim = Mth.wrapDegrees(toAim + passBias * 0.5f);
        }
        hudAngle = toAim;
        if (bestPassScore <= 0.15) hudStatus = "DRIVE";

        // TYLKO przy ekstremalnym kącie tnij gaz – normalne zakręty jadą na full
        if (Math.abs(toAim) > 85) {
            boolean left = toAim < 0 && turnRate > -12;
            boolean right = toAim > 0 && turnRate < 12;
            // nawet przy dużym kącie trzymaj lekki gaz jeśli jeszcze jedziesz
            boolean thrust = Math.abs(toAim) < 130 && v < 1.2;
            boolean back = Math.abs(toAim) > 150 && v < 0.2;
            keys(mc, thrust, back, left, right);
            lineY = iceY + 1.15;
            return;
        }

        // model predykcji – wybór sterowania BEZ utraty prędkości
        double friction = mc.level.getBlockState(BlockPos.containing(pos.x, iceY + 0.5, pos.z))
                .getBlock().getFriction();
        double maxV = maxSpeed / 20.0;
        double bestScore = -Double.MAX_VALUE;
        int bestS = 0;
        boolean bestUp = true;

        for (int s1 = -1; s1 <= 1; s1++) {
            for (int s2 = -1; s2 <= 1; s2++) {
                int[] sw = (s1 == s2) ? new int[]{ HORIZON } : SWITCH_AT;
                for (int t1 : sw) {
                    for (int u = 0; u < 2; u++) {
                        boolean up = u == 0;
                        double score = simulate(mc, pos.x, pos.z, vel.x, vel.z,
                                yaw, turnRate, friction, iceY, s1, t1, s2, up, maxV);
                        // MOCNA preferencja gazu – zakręty na full speed
                        if (up) score += 4.5;
                        else score -= 3.0;
                        if (s1 == lastS && up == lastUp) score += 1.5;
                        if (s1 != 0 && Math.signum(s1) == Math.signum(toAim)) score += 1.2;
                        // przy PASS preferuj skręt w stronę wyprzedzania
                        if (bestPassScore > 0.15 && s1 != 0
                                && Math.signum(s1) == Math.signum(passBias)) score += 2.5;
                        if (score > bestScore) {
                            bestScore = score;
                            bestS = s1;
                            bestUp = up;
                        }
                    }
                }
            }
        }
        lastS = bestS;
        lastUp = bestUp;
        // prawie zawsze gaz – only cut if simulate really hated throttle
        keys(mc, bestUp || Math.abs(toAim) < 35, false, bestS < 0, bestS > 0);
        lineY = iceY + 1.15;
    }

    private void updateObstacles(Minecraft mc, AbstractBoat boat) {
        List<double[]> list = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        var box = boat.getBoundingBox().inflate(100);
        for (AbstractBoat b : mc.level.getEntitiesOfClass(AbstractBoat.class, box, e -> e != boat))
            addObstacle(list, seen, b.getId(), b.getX(), b.getZ(), 0.85);
        for (var p : mc.level.getEntitiesOfClass(net.minecraft.world.entity.player.Player.class, box,
                e -> e != mc.player && e.getVehicle() == null))
            addObstacle(list, seen, p.getId(), p.getX(), p.getZ(), 0.4);
        others.keySet().retainAll(seen);
        obstacles = list.toArray(new double[0][]);
    }

    private void addObstacle(List<double[]> out, Set<Integer> seen, int id, double x, double z, double r) {
        seen.add(id);
        double[] o = others.get(id);
        double vx = 0, vz = 0;
        if (o != null) {
            vx = 0.55 * o[2] + 0.45 * (x - o[0]);
            vz = 0.55 * o[3] + 0.45 * (z - o[1]);
            if (Math.hypot(vx, vz) > 5) { vx = 0; vz = 0; }
        }
        others.put(id, new double[]{ x, z, vx, vz });
        out.add(new double[]{ x, z, vx, vz, r });
    }

    private double simulate(Minecraft mc, double x, double z, double vx, double vz,
                            double yaw, double yawRate, double fr, int iceY,
                            int s1, int t1, int s2, boolean up, double maxV) {
        double soft = 0;
        for (int t = 0; t < HORIZON; t++) {
            int s = t < t1 ? s1 : s2;
            vx *= fr; vz *= fr;
            yawRate = yawRate * fr + s;
            yaw += yawRate;
            boolean thrust = up && Math.hypot(vx, vz) < maxV;
            double f = thrust ? 0.04 : (s != 0 ? 0.005 : 0);
            double rad = Math.toRadians(yaw);
            vx += -Math.sin(rad) * f;
            vz += Math.cos(rad) * f;
            x += vx; z += vz;
            if (s != 0) soft += 0.03; // mniejsza kara za skręt = szybsze zakręty

            int hit = hull(mc, x, z, yaw, iceY);
            for (double[] o : obstacles) {
                double d = Math.hypot(x - (o[0] + o[2] * (t + 1.5)), z - (o[1] + o[3] * (t + 1.5)));
                double hard = 0.9 + o[4];
                if (d < hard) hit = 2;
                else if (d < hard + 1.6) { soft += 8.0; if (hit == 0) hit = 1; }
                else if (d < hard + 3.5) soft += 3.5; // silne omijanie / wyprzedzanie
                else if (d < hard + 5.5) soft += 1.2;
            }
            if (hit == 2) return progress(x, z) - 420 + 2.2 * t - soft;
            if (hit == 1) soft += 3.0;
        }
        // DUŻY bonus za utrzymanie prędkości – priorytet nr 1
        double speedBonus = Math.hypot(vx, vz) * 14;
        return progress(x, z) + speedBonus - soft - 0.25 * Math.abs(yawRate);
    }

    private int hull(Minecraft mc, double x, double z, double yaw, int y) {
        double rad = Math.toRadians(yaw), sn = Math.sin(rad), cs = Math.cos(rad);
        if (!probe(mc, x, z, sn, cs, safety, y)) return 2;
        return probe(mc, x, z, sn, cs, safety + 0.28, y) ? 0 : 1;
    }

    private boolean probe(Minecraft mc, double x, double z, double sn, double cs, double h, int y) {
        for (int i = 0; i < 8; i++) {
            double lx = LX[i] * h, lz = LZ[i] * h;
            double px = x + lx * cs - lz * sn;
            double pz = z + lx * sn + lz * cs;
            if (!free(mc, terrain, Mth.floor(px), Mth.floor(pz), y)) return false;
        }
        return true;
    }

    private void buildRoute() {
        int n = path.size();
        rx = new double[n];
        rz = new double[n];
        rs = new double[n];
        double s = 0;
        for (int i = 0; i < n; i++) {
            rx[i] = path.get(i).x + 0.5;
            rz[i] = path.get(i).z + 0.5;
            if (i > 0) s += Math.hypot(rx[i] - rx[i - 1], rz[i] - rz[i - 1]);
            rs[i] = s;
        }
    }

    private double progress(double px, double pz) {
        if (rx.length == 0) return 0;
        int best = 0;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < rx.length; i++) {
            double d = (rx[i] - px) * (rx[i] - px) + (rz[i] - pz) * (rz[i] - pz);
            if (d < bd) { bd = d; best = i; }
        }
        double s = rs[best];
        if (best == rx.length - 1 && best > 0) {
            double dx = rx[best] - rx[best - 1], dz = rz[best] - rz[best - 1];
            double l = Math.max(0.001, Math.hypot(dx, dz));
            s += Math.max(0, ((px - rx[best]) * dx + (pz - rz[best]) * dz) / l);
        }
        return s - 0.12 * Math.sqrt(bd);
    }

    private int findIceY(Minecraft mc, Vec3 pos) {
        int y0 = Mth.floor(pos.y - 0.5);
        for (int dy = 0; dy <= 2; dy++)
            if (mc.level.getBlockState(BlockPos.containing(pos.x, y0 - dy + 0.5, pos.z)).is(BlockTags.ICE))
                return y0 - dy;
        return y0;
    }

    // ========== HUD (lewy górny róg) ==========
    private void drawHud(GuiGraphics g) {
        if (!active) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.options.hideGui) return;

        int x = 6, y = 6;
        int w = 118, h = 78;

        // tło
        g.fill(x, y, x + w, y + h, 0xC0101218);
        g.fill(x, y, x + w, y + 1, 0xFF3AA0FF);
        g.fill(x, y + h - 1, x + w, y + h, 0xFF3AA0FF);

        int ty = y + 5;
        g.drawString(mc.font, "§bLodPilot §7[" + hudStatus + "]", x + 5, ty, 0xFFFFFF, false);
        ty += 11;

        // klawisze
        String keys = String.format("§7W:%s §7S:%s §7A:%s §7D:%s",
                hudUp ? "§a●" : "§8○",
                hudDown ? "§c●" : "§8○",
                hudLeft ? "§e●" : "§8○",
                hudRight ? "§e●" : "§8○");
        g.drawString(mc.font, keys, x + 5, ty, 0xFFFFFF, false);
        ty += 11;

        // kąt
        String angCol = Math.abs(hudAngle) < 15 ? "§a" : Math.abs(hudAngle) < 40 ? "§e" : "§c";
        g.drawString(mc.font, String.format("§7Kąt: %s%.1f°", angCol, hudAngle), x + 5, ty, 0xFFFFFF, false);
        ty += 11;

        // prędkość
        double kmh = hudSpeed * 3.6; // 1 block ≈ 1 m
        String spdCol = hudSpeed > 50 ? "§a" : hudSpeed > 20 ? "§e" : "§7";
        g.drawString(mc.font, String.format("§7V: %s%.1f §7b/s", spdCol, hudSpeed), x + 5, ty, 0xFFFFFF, false);
        ty += 10;
        g.drawString(mc.font, String.format("§7   %s%.0f §7u/h", spdCol, kmh), x + 5, ty, 0xFFFFFF, false);
        ty += 11;

        // ścieżka
        g.drawString(mc.font, "§7Trasa: §f" + path.size() + " §7pkt", x + 5, ty, 0xFFFFFF, false);
    }

    // ========== linia trasy ==========
    private void draw(WorldRenderContext ctx) {
        if (!active || !showLine || path.size() < 2 || ctx.consumers() == null) return;
        PoseStack stack = ctx.matrixStack();
        Vec3 cam = ctx.camera().getPosition();
        VertexConsumer lines = ctx.consumers().getBuffer(RenderType.lines());
        stack.pushPose();
        stack.translate(-cam.x, -cam.y, -cam.z);
        PoseStack.Pose pose = stack.last();
        for (int i = 1; i < path.size(); i++) {
            Node a = path.get(i - 1), b = path.get(i);
            float nx = b.x - a.x, nz = b.z - a.z;
            float len = Math.max(0.001f, (float) Math.hypot(nx, nz));
            for (Node n : new Node[]{ a, b }) {
                lines.addVertex(pose, n.x + 0.5f, (float) lineY, n.z + 0.5f)
                        .setColor(0xFF00C8FF)
                        .setNormal(pose, nx / len, 0, nz / len);
            }
        }
        stack.popPose();
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }

    // ========== A* pathfinding ==========
    private final class Search {
        final Vec3 pos;
        final int sx, sz, iceY;
        final double fx, fz;
        final Long2DoubleOpenHashMap best = new Long2DoubleOpenHashMap();
        final PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::priority));
        Node result;
        double resultScore = -Double.MAX_VALUE;
        int expanded;

        Search(Vec3 pos, float yaw, int iceY) {
            this.pos = pos;
            this.iceY = iceY;
            sx = Mth.floor(pos.x);
            sz = Mth.floor(pos.z);
            fx = -Math.sin(Math.toRadians(yaw));
            fz = Math.cos(Math.toRadians(yaw));
            best.defaultReturnValue(Double.MAX_VALUE);
            result = new Node(sx, sz, 0, 0, null);
            open.add(result);
            best.put(key(sx, sz), 0.0);
        }

        boolean step(Minecraft mc, int budget) {
            Long2ByteOpenHashMap cache = terrain, penalties = penaltyCache;
            int done = 0;
            while (!open.isEmpty() && expanded < MAX_NODES && done < budget) {
                Node n = open.poll();
                if (n.cost > best.get(key(n.x, n.z))) continue;
                expanded++;
                done++;

                double dx = n.x + 0.5 - pos.x, dz = n.z + 0.5 - pos.z;
                double score = goal == null
                        ? n.len + 0.6 * (dx * fx + dz * fz)
                        : -Math.hypot(goal[0] - n.x, goal[1] - n.z);
                if (score > resultScore) { result = n; resultScore = score; }
                if (goal != null && n.x == goal[0] && n.z == goal[1]) {
                    result = n;
                    return true;
                }

                for (int ox = -1; ox <= 1; ox++) for (int oz = -1; oz <= 1; oz++) {
                    if (ox == 0 && oz == 0) continue;
                    int x = n.x + ox, z = n.z + oz;
                    if (Math.abs(x - sx) > RANGE || Math.abs(z - sz) > RANGE) continue;
                    if (!free(mc, cache, x, z, iceY)) continue;
                    if (ox != 0 && oz != 0
                            && (!free(mc, cache, x, n.z, iceY) || !free(mc, cache, n.x, z, iceY)))
                        continue;
                    double tx = x + 0.5 - pos.x, tz = z + 0.5 - pos.z;
                    // nie zawracaj
                    if (tx * fx + tz * fz < -1.2 && (goal == null || Math.hypot(tx, tz) < 10))
                        continue;

                    double cost = n.cost + Math.hypot(ox, oz)
                            + penalty(mc, cache, penalties, x, z, iceY);
                    // kara za ostre zakręty → gładka trasa
                    if (n.parent != null) {
                        int pox = n.x - n.parent.x, poz = n.z - n.parent.z;
                        double turn = (pox * ox + poz * oz)
                                / (Math.hypot(pox, poz) * Math.hypot(ox, oz) + 1e-6);
                        if (turn < 0.5) cost += 1.6;
                        if (turn < 0.1) cost += 2.8;
                        if (turn < -0.3) cost += 5.5;
                    }
                    if (cost < best.get(key(x, z))) {
                        best.put(key(x, z), cost);
                        double h = goal == null
                                ? -0.85 * (tx * fx + tz * fz)
                                : Math.hypot(goal[0] - x, goal[1] - z);
                        open.add(new Node(x, z, cost, cost + h, n, n.len + Math.hypot(ox, oz)));
                    }
                }
            }
            return open.isEmpty() || expanded >= MAX_NODES;
        }

        List<Node> build() {
            LinkedList<Node> out = new LinkedList<>();
            for (Node n = result; n != null; n = n.parent) out.addFirst(n);
            return new ArrayList<>(out);
        }
    }

    private boolean free(Minecraft mc, Long2ByteOpenHashMap cache, int x, int z, int y) {
        long k = key(x, z);
        byte c = cache.get(k);
        if (c == 0) {
            BlockPos ice = new BlockPos(x, y, z);
            BlockPos above = ice.above();
            BlockState iceState = mc.level.getBlockState(ice);
            BlockState aboveState = mc.level.getBlockState(above);
            // musi być lód + puste powietrze nad nim + zero niebezpiecznych bloków
            boolean ok = iceState.is(BlockTags.ICE)
                    && aboveState.getCollisionShape(mc.level, above).isEmpty()
                    && !isDangerBlock(iceState)
                    && !isDangerBlock(aboveState);
            // sprawdź też sąsiadów 1x1 nad torem (czerwone bloki / magma z particles)
            if (ok) {
                for (int ox = -1; ox <= 1 && ok; ox++)
                    for (int oz = -1; oz <= 1 && ok; oz++) {
                        if (ox == 0 && oz == 0) continue;
                        BlockState n = mc.level.getBlockState(new BlockPos(x + ox, y, z + oz));
                        BlockState na = mc.level.getBlockState(new BlockPos(x + ox, y + 1, z + oz));
                        if (isDangerBlock(n) || isDangerBlock(na)) ok = false;
                    }
            }
            c = (byte) (ok ? 1 : 2);
            cache.put(k, c);
        }
        return c == 1;
    }

    /** Magma (particles), ogień, lawy, kaktus, czerwone bloki – omijaj. */
    private boolean isDangerBlock(BlockState s) {
        if (s.isAir()) return false;
        if (s.is(Blocks.MAGMA_BLOCK) || s.is(Blocks.FIRE) || s.is(Blocks.SOUL_FIRE)
                || s.is(Blocks.LAVA) || s.is(Blocks.CACTUS)
                || s.is(Blocks.SWEET_BERRY_BUSH) || s.is(Blocks.WITHER_ROSE)
                || s.is(Blocks.CAMPFIRE) || s.is(Blocks.SOUL_CAMPFIRE)
                || s.is(Blocks.REDSTONE_BLOCK) || s.is(Blocks.TNT))
            return true;
        // czerwone warianty popularnych bloków (bariery na torach)
        if (s.is(Blocks.RED_WOOL) || s.is(Blocks.RED_CONCRETE) || s.is(Blocks.RED_CONCRETE_POWDER)
                || s.is(Blocks.RED_TERRACOTTA) || s.is(Blocks.RED_STAINED_GLASS)
                || s.is(Blocks.RED_STAINED_GLASS_PANE) || s.is(Blocks.RED_CARPET)
                || s.is(Blocks.RED_BED) || s.is(Blocks.RED_BANNER)
                || s.is(Blocks.RED_GLAZED_TERRACOTTA) || s.is(Blocks.RED_SHULKER_BOX)
                || s.is(Blocks.RED_CANDLE) || s.is(Blocks.NETHER_WART_BLOCK)
                || s.is(Blocks.REDSTONE_LAMP) || s.is(Blocks.CRIMSON_NYLIUM)
                || s.is(Blocks.NETHERRACK) || s.is(Blocks.NETHER_BRICKS))
            return true;
        return false;
    }

    private double penalty(Minecraft mc, Long2ByteOpenHashMap cache,
                           Long2ByteOpenHashMap done, int x, int z, int y) {
        long k = key(x, z);
        double terrainPen;
        if (done.containsKey(k)) {
            terrainPen = done.get(k);
        } else {
            terrainPen = 0;
            search:
            for (int r = 1; r <= 3; r++)
                for (int ox = -r; ox <= r; ox++)
                    for (int oz = -r; oz <= r; oz++) {
                        if (Math.max(Math.abs(ox), Math.abs(oz)) != r) continue;
                        int nx = x + ox, nz = z + oz;
                        if (!free(mc, cache, nx, nz, y)) {
                            terrainPen = r == 1 ? 18 : r == 2 ? 8 : 3;
                            break search;
                        }
                        BlockState st = mc.level.getBlockState(new BlockPos(nx, y + 1, nz));
                        if (isDangerBlock(st)) {
                            terrainPen = Math.max(terrainPen, r == 1 ? 24 : 12);
                            break search;
                        }
                    }
            done.put(k, (byte) Math.min(127, (int) terrainPen));
        }
        // silna kara za inne łódki – A* planuje tor do wyprzedzania
        double boatPen = 0;
        for (double[] o : obstacles) {
            double ox = o[0] + o[2] * 8;
            double oz = o[1] + o[3] * 8;
            double d = Math.hypot(x + 0.5 - ox, z + 0.5 - oz);
            if (d < 2.0) boatPen += 22;
            else if (d < 3.5) boatPen += 14;
            else if (d < 5.5) boatPen += 8;
            else if (d < 8.5) boatPen += 3.5;
            else if (d < 12) boatPen += 1.2;
        }
        return terrainPen + boatPen;
    }
}
