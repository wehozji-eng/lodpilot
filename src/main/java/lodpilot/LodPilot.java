/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap
 *  it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
 *  net.fabricmc.api.ClientModInitializer
 *  net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
 *  net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
 *  net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents
 *  net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext
 *  net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents
 *  net.minecraft.class_10255
 *  net.minecraft.class_1297
 *  net.minecraft.class_1657
 *  net.minecraft.class_1921
 *  net.minecraft.class_1922
 *  net.minecraft.class_2338
 *  net.minecraft.class_238
 *  net.minecraft.class_243
 *  net.minecraft.class_2561
 *  net.minecraft.class_304
 *  net.minecraft.class_310
 *  net.minecraft.class_3481
 *  net.minecraft.class_3532
 *  net.minecraft.class_3675$class_307
 *  net.minecraft.class_4587
 *  net.minecraft.class_4587$class_4665
 *  net.minecraft.class_4588
 *  net.minecraft.class_746
 */
package lodpilot;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.class_10255;
import net.minecraft.class_1297;
import net.minecraft.class_1657;
import net.minecraft.class_1921;
import net.minecraft.class_1922;
import net.minecraft.class_2338;
import net.minecraft.class_238;
import net.minecraft.class_243;
import net.minecraft.class_2561;
import net.minecraft.class_304;
import net.minecraft.class_310;
import net.minecraft.class_3481;
import net.minecraft.class_3532;
import net.minecraft.class_3675;
import net.minecraft.class_4587;
import net.minecraft.class_4588;
import net.minecraft.class_746;

public class LodPilot
implements ClientModInitializer {
    private static final int RANGE = 128;
    private static final int MAX_NODES = 3200;
    private static final int HORIZON = 45;
    private static final int[] SWITCH_AT = new int[]{4, 9, 15, 22, 30};
    private static final double[] LX = new double[]{-1.0, -1.0, 1.0, 1.0, 0.0, 0.0, -1.0, 1.0};
    private static final double[] LZ = new double[]{-1.0, 1.0, -1.0, 1.0, -1.0, 1.0, 0.0, 0.0};
    private boolean active;
    private class_304 toggleKey;
    private double curSafety = 0.78;
    private double pYaw;
    private int[] goal;
    private double maxSpeed = 80.0;
    private double safety = 0.78;
    private List<Node> path = List.of();
    private int ticks;
    private float lastYaw;
    private double lineY;
    private float course;
    private int stuck;
    private int reverse;
    private final Long2ByteOpenHashMap terrain = new Long2ByteOpenHashMap();
    private final Long2ByteOpenHashMap penaltyCache = new Long2ByteOpenHashMap();
    private int cacheY = Integer.MIN_VALUE;
    private int cacheAge;
    private boolean showLine = true;
    private Search search;
    private final Map<Integer, double[]> others = new HashMap<Integer, double[]>();
    private double[][] obstacles = new double[0][];
    private int offBoat;
    private int errors;
    private int lastS;
    private boolean lastUp = true;
    private List<Node> routeFor = List.of();
    private double[] rx = new double[0];
    private double[] rz = new double[0];
    private double[] rs = new double[0];

    public void onInitializeClient() {
        ClientSendMessageEvents.ALLOW_CHAT.register(msg -> {
            if (!msg.startsWith("#")) {
                return true;
            }
            this.command(msg.substring(1).trim().split("\\s+"));
            return false;
        });
        this.toggleKey = KeyBindingHelper.registerKeyBinding((class_304)new class_304("LodPilot start/stop", class_3675.class_307.field_1668, 89, "LodPilot"));
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(this::draw);
    }

    private void command(String[] a) {
        class_310 mc = class_310.method_1551();
        try {
            switch (a[0]) {
                case "lod": {
                    this.goal = null;
                    this.start("Jad\u0119 przed siebie.");
                    break;
                }
                case "goto": {
                    this.goal = new int[]{Integer.parseInt(a[1]), Integer.parseInt(a[2])};
                    this.start("Cel: " + this.goal[0] + ", " + this.goal[1]);
                    break;
                }
                case "speed": {
                    this.maxSpeed = Double.parseDouble(a[1]);
                    this.say("Limit: " + this.maxSpeed);
                    break;
                }
                case "zapas": {
                    this.safety = Double.parseDouble(a[1]);
                    this.say("Zapas \u0142\u00f3dki: " + this.safety + " (domy\u015blnie 0.78)");
                    break;
                }
                case "linia": {
                    this.showLine = !this.showLine;
                    this.say("Linia trasy: " + (this.showLine ? "w\u0142\u0105czona" : "wy\u0142\u0105czona"));
                    break;
                }
                case "stop": {
                    this.stop(mc, "Stop.");
                    break;
                }
                default: {
                    this.say("#lod, #goto x z, #speed n, #zapas n, #linia, #stop");
                    break;
                }
            }
        }
        catch (RuntimeException e) {
            this.say("Z\u0142a komenda. #lod, #goto x z, #speed n, #zapas n, #linia, #stop");
        }
    }

    private void start(String text) {
        this.active = true;
        this.resetRun();
        this.say(text);
    }

    private void resetRun() {
        this.path = List.of();
        this.ticks = 0;
        this.stuck = 0;
        this.reverse = 0;
        this.search = null;
        this.offBoat = 0;
        this.lastS = 0;
        this.lastUp = true;
    }

    private void say(String s) {
        class_746 player = class_310.method_1551().field_1724;
        if (player != null) {
            player.method_7353((class_2561)class_2561.method_43470((String)("[LodPilot] " + s)), false);
        }
    }

    private void keys(class_310 mc, boolean up, boolean down, boolean left, boolean right) {
        mc.field_1690.field_1894.method_23481(up);
        mc.field_1690.field_1881.method_23481(down);
        mc.field_1690.field_1913.method_23481(left);
        mc.field_1690.field_1849.method_23481(right);
    }

    private void stop(class_310 mc, String why) {
        this.active = false;
        this.path = List.of();
        this.keys(mc, false, false, false, false);
        this.say(why);
    }

    private void tick(class_310 mc) {
        block6: {
            while (this.toggleKey.method_1436()) {
                if (this.active) {
                    this.stop(mc, "Wy\u0142\u0105czony.");
                    continue;
                }
                if (mc.field_1724 != null && mc.field_1724.method_5854() instanceof class_10255) {
                    this.goal = null;
                    this.start("W\u0142\u0105czony. Jad\u0119 przed siebie.");
                    continue;
                }
                this.say("Najpierw wsi\u0105d\u017a do \u0142\u00f3dki.");
            }
            if (!this.active) {
                return;
            }
            try {
                this.drive(mc);
            }
            catch (RuntimeException e) {
                if (this.errors++ != 0) break block6;
                this.say("B\u0142\u0105d (dzia\u0142am dalej): " + String.valueOf(e));
            }
        }
    }

    private void drive(class_310 mc) {
        boolean limp;
        double goalDist;
        if (mc.field_1724 == null || mc.field_1687 == null) {
            this.active = false;
            return;
        }
        class_1297 class_12972 = mc.field_1724.method_5854();
        if (!(class_12972 instanceof class_10255)) {
            this.keys(mc, false, false, false, false);
            if (++this.offBoat > 60) {
                this.stop(mc, "Nie siedzisz w \u0142\u00f3dce, wy\u0142\u0105czony.");
            }
            return;
        }
        class_10255 boat = (class_10255)class_12972;
        if (this.offBoat > 0) {
            this.resetRun();
        }
        class_243 pos = boat.method_19538();
        float yaw = boat.method_36454();
        class_243 vel = boat.method_18798();
        double v = vel.method_37267();
        float turnRate = this.ticks == 0 ? 0.0f : class_3532.method_15393((float)(yaw - this.lastYaw));
        this.lastYaw = yaw;
        double d = goalDist = this.goal == null ? Double.MAX_VALUE : Math.hypot((double)this.goal[0] + 0.5 - pos.field_1352, (double)this.goal[1] + 0.5 - pos.field_1350);
        if (goalDist < 4.0) {
            this.stop(mc, "Dojecha\u0142em.");
            return;
        }
        int iceY = this.findIceY(mc, pos);
        if (this.ticks == 0) {
            float f = this.course = v > 0.02 ? (float)Math.toDegrees(Math.atan2(-vel.field_1352, vel.field_1350)) : mc.field_1724.method_36454();
        }
        if (iceY != this.cacheY || ++this.cacheAge > 200) {
            this.terrain.clear();
            this.penaltyCache.clear();
            this.cacheY = iceY;
            this.cacheAge = 0;
        }
        if (this.reverse > 0) {
            ++this.ticks;
            if (--this.reverse == 0) {
                this.path = List.of();
                this.search = null;
            }
            boolean toLeft = class_3532.method_15393((float)(this.course - yaw)) < 0.0f;
            this.keys(mc, false, true, toLeft && turnRate > -4.0f, !toLeft && turnRate < 4.0f);
            return;
        }
        boolean touched = !mc.field_1687.method_8333((class_1297)boat, boat.method_5829().method_1014(1.5), e -> e != mc.field_1724 && (e instanceof class_10255 || e instanceof class_1657)).isEmpty();
        this.stuck = v < 0.05 && this.ticks > 60 && (double)Math.abs(turnRate) < 0.5 ? this.stuck + 1 : 0;
        if (this.stuck > (touched ? 40 : 18)) {
            this.stuck = 0;
            this.reverse = 28; // a bit longer reverse to clear obstacles better
        }
        if (!this.free(mc, this.terrain, class_3532.method_15357((double)pos.field_1352), class_3532.method_15357((double)pos.field_1350), iceY)) {
            ++this.ticks;
            int bx = 0;
            int bz = 0;
            double bd = Double.MAX_VALUE;
            for (int r = 1; r <= 8 && bd == Double.MAX_VALUE; ++r) {
                for (int ox = -r; ox <= r; ++ox) {
                    for (int oz = -r; oz <= r; ++oz) {
                        double d2;
                        int qz;
                        int qx;
                        if (Math.max(Math.abs(ox), Math.abs(oz)) != r || !this.free(mc, this.terrain, qx = class_3532.method_15357((double)pos.field_1352) + ox, qz = class_3532.method_15357((double)pos.field_1350) + oz, iceY) || !((d2 = Math.hypot((double)qx + 0.5 - pos.field_1352, (double)qz + 0.5 - pos.field_1350)) < bd)) continue;
                        bd = d2;
                        bx = qx;
                        bz = qz;
                    }
                }
            }
            if (bd != Double.MAX_VALUE) {
                double toIce = class_3532.method_15393((float)((float)Math.toDegrees(Math.atan2(-((double)bx + 0.5 - pos.field_1352), (double)bz + 0.5 - pos.field_1350)) - yaw));
                this.keys(mc, Math.abs(toIce) < 50.0 && v < 0.6, false, toIce < -4.0 && turnRate > -8.0f, toIce > 4.0 && turnRate < 8.0f);
                return;
            }
        }
        // Replan only when needed – keeps path stable mid-turn
        boolean needReplan = this.path.size() < 3 || this.ticks % 40 == 0;
        if (this.search == null && needReplan) {
            this.search = new Search(pos, this.course, iceY);
        }
        ++this.ticks;
        if (this.search != null && this.search.step(mc, 600)) {
            List<Node> candidate = this.search.build();
            this.search = null;
            // Accept new path only if it doesn't reverse relative to current course
            if (candidate.size() >= 3) {
                Node a = candidate.get(Math.min(2, candidate.size() - 1));
                double ndx = a.x + 0.5 - pos.field_1352;
                double ndz = a.z + 0.5 - pos.field_1350;
                double forward = -Math.sin(Math.toRadians(this.course)) * ndx
                        + Math.cos(Math.toRadians(this.course)) * ndz;
                if (forward > -2.0 || this.path.size() < 3) {
                    this.path = candidate;
                }
            }
        }
        if (this.path.size() < 3 && this.ticks < 30) {
            this.keys(mc, false, false, false, false);
            return;
        }
        boolean limp = this.path.size() < 3;
        if (limp) {
            int x0 = class_3532.method_15357((double)pos.field_1352);
            int z0 = class_3532.method_15357((double)pos.field_1350);
            double cx = -Math.sin(Math.toRadians(this.course));
            double cz = Math.cos(Math.toRadians(this.course));
            this.path = List.of(new Node(x0, z0, 0.0, 0.0, null),
                    new Node(class_3532.method_15357((double)(pos.field_1352 + cx * 8.0)), class_3532.method_15357((double)(pos.field_1350 + cz * 8.0)), 0.0, 0.0, null),
                    new Node(class_3532.method_15357((double)(pos.field_1352 + cx * 16.0)), class_3532.method_15357((double)(pos.field_1350 + cz * 16.0)), 0.0, 0.0, null));
        }
        if (this.routeFor != this.path) {
            this.buildRoute();
            this.routeFor = this.path;
        }
        if (this.rx.length < 2) {
            this.keys(mc, true, false, false, false);
            return;
        }
        // Prefer higher progress when distances similar (avoids jumping to wrong branch)
        int near = 0;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; i < this.rx.length; ++i) {
            double dd = Math.hypot(this.rx[i] - pos.field_1352, this.rz[i] - pos.field_1350);
            if (dd < bestD - 0.5 || (Math.abs(dd - bestD) < 0.8 && this.rs[i] > this.rs[near])) {
                bestD = dd;
                near = i;
            }
        }
        // Adaptive lookahead – ice boats need more distance at high speed
        double lookDist = Math.max(12.0, 16.0 + v * 32.0);
        double aimX = this.rx[Math.min(near + 1, this.rx.length - 1)];
        double aimZ = this.rz[Math.min(near + 1, this.rz.length - 1)];
        double accumulated = 0.0;
        for (int i = near; i < this.rx.length - 1; ++i) {
            double seg = Math.hypot(this.rx[i + 1] - this.rx[i], this.rz[i + 1] - this.rz[i]);
            if (accumulated + seg >= lookDist) {
                double f = (lookDist - accumulated) / Math.max(0.001, seg);
                aimX = this.rx[i] + f * (this.rx[i + 1] - this.rx[i]);
                aimZ = this.rz[i] + f * (this.rz[i + 1] - this.rz[i]);
                break;
            }
            accumulated += seg;
            aimX = this.rx[i + 1];
            aimZ = this.rz[i + 1];
        }
        double aimYaw = Math.toDegrees(Math.atan2(-(aimX - pos.field_1352), aimZ - pos.field_1350));
        float delta = class_3532.method_15393((float)((float)aimYaw - this.course));
        // Limit turn rate more when angle is large – prevents sudden 180° flips
        float maxTurn = Math.abs(delta) > 80.0f ? 2.0f : (Math.abs(delta) > 45.0f ? 3.5f : 5.5f);
        this.course += class_3532.method_15363(delta, -maxTurn, maxTurn);
        this.updateObstacles(mc, boat);
        double toAim = class_3532.method_15393((float)((float)aimYaw - yaw));
        // Large heading error: steer only (or slight reverse if almost stopped and ~180°)
        if (Math.abs(toAim) > 60.0) {
            boolean left = toAim < 0.0 && turnRate > -10.0f;
            boolean right = toAim > 0.0 && turnRate < 10.0f;
            boolean thrust = Math.abs(toAim) < 100.0 && v < 0.45;
            boolean back = Math.abs(toAim) > 140.0 && v < 0.15;
            this.keys(mc, thrust, back, left, right);
            this.lineY = (double)iceY + 1.2;
            return;
        }
        this.curSafety = this.safety;
        if (!this.probe(mc, pos.field_1352, pos.field_1350, this.curSafety, iceY)) {
            this.curSafety = 0.62;
        }
        if (!this.probe(mc, pos.field_1352, pos.field_1350, this.curSafety, iceY)) {
            this.curSafety = 0.4;
        }
        double friction = mc.field_1687.method_8320(class_2338.method_49637((double)pos.field_1352, (double)((double)iceY + 0.5), (double)pos.field_1350)).method_26204().method_9499();
        double maxV = this.maxSpeed / 20.0;
        double bestScore = -1.7976931348623157E308;
        int bestS = 0;
        boolean bestUp = true;
        for (int s1 = -1; s1 <= 1; ++s1) {
            for (int s2 = -1; s2 <= 1; ++s2) {
                int[] switches;
                int[] nArray;
                if (s1 == s2) {
                    int[] nArray2 = new int[1];
                    nArray = nArray2;
                    nArray2[0] = 45;
                } else {
                    nArray = SWITCH_AT;
                }
                for (int t1 : switches = nArray) {
                    for (int u = 0; u < 2; ++u) {
                        boolean up = u == 0;
                        double score = this.simulate(mc, pos.field_1352, pos.field_1350, vel.field_1352, vel.field_1350, yaw, turnRate, friction, iceY, s1, t1, s2, up, maxV);
                        if (s1 == this.lastS && up == this.lastUp) {
                            score += 1.5;
                        }
                        if (!(score > bestScore)) continue;
                        bestScore = score;
                        bestS = s1;
                        bestUp = up;
                    }
                }
            }
        }
        this.lastS = bestS;
        this.lastUp = bestUp;
        this.keys(mc, bestUp, false, bestS < 0, bestS > 0);
        this.lineY = (double)iceY + 1.2;
    }

    private void updateObstacles(class_310 mc, class_10255 boat) {
        ArrayList<double[]> list = new ArrayList<double[]>();
        HashSet<Integer> seen = new HashSet<Integer>();
        class_238 box = boat.method_5829().method_1014(160.0);
        for (class_10255 b : mc.field_1687.method_8390(class_10255.class, box, e -> e != boat)) {
            this.addObstacle(list, seen, b.method_5628(), b.method_23317(), b.method_23321(), 0.6875, boat);
        }
        for (class_1657 p : mc.field_1687.method_8390(class_1657.class, box, e -> e != mc.field_1724 && e.method_5854() == null)) {
            this.addObstacle(list, seen, p.method_5628(), p.method_23317(), p.method_23321(), 0.3, boat);
        }
        this.others.keySet().retainAll(seen);
        this.obstacles = (double[][])list.toArray((T[])new double[0][]);
    }

    private void addObstacle(List<double[]> out, Set<Integer> seen, int id, double x, double z, double half, class_10255 me) {
        seen.add(id);
        double[] o = this.others.get(id);
        double vx = 0.0;
        double vz = 0.0;
        if (o != null && Math.hypot(vx = 0.6 * o[2] + 0.4 * (x - o[0]), vz = 0.6 * o[3] + 0.4 * (z - o[1])) > 4.5) {
            vx = 0.0;
            vz = 0.0;
        }
        this.others.put(id, new double[]{x, z, vx, vz});
        double nominal = 0.6875 + half + 0.1;
        double cheb = Math.max(Math.abs(x - me.method_23317()), Math.abs(z - me.method_23321()));
        double hard = class_3532.method_15350((double)(cheb - 0.05), (double)0.2, (double)nominal);
        out.add(new double[]{x, z, vx, vz, nominal, hard});
    }

    private double simulate(class_310 mc, double x, double z, double vx, double vz, double yaw, double yawRate, double fr, int iceY, int s1, int t1, int s2, boolean up, double maxV) {
        double soft = 0.0;
        for (int t = 0; t < 45; ++t) {
            int hit;
            boolean thrust;
            int s = t < t1 ? s1 : s2;
            yawRate = yawRate * fr + (double)s;
            boolean bl = thrust = up && Math.hypot(vx *= fr, vz *= fr) < maxV;
            double f = thrust ? 0.04 : (s != 0 ? 0.005 : 0.0);
            double rad = Math.toRadians(yaw += yawRate);
            double sn = Math.sin(rad);
            double cs = Math.cos(rad);
            double x0 = x;
            double z0 = z;
            x += (vx += -sn * f);
            z += (vz += cs * f);
            if (s != 0) {
                soft += 0.06;
            }
            if ((hit = this.hull(mc, x, z, iceY)) != 2) {
                int steps = (int)Math.min(6.0, Math.ceil(Math.hypot(vx, vz)));
                for (int k = 1; k < steps && hit != 2; ++k) {
                    double fk = (double)k / (double)steps;
                    if (this.probe(mc, x0 + vx * fk, z0 + vz * fk, this.curSafety, iceY)) continue;
                    hit = 2;
                }
            }
            for (double[] o : this.obstacles) {
                double ax = x0 - (o[0] + o[2] * (double)t);
                double az = z0 - (o[1] + o[3] * (double)t);
                double bx = x - (o[0] + o[2] * (double)(t + 1));
                double bz = z - (o[1] + o[3] * (double)(t + 1));
                if (LodPilot.segInBox(ax, az, bx, bz, o[5])) {
                    hit = 2;
                    continue;
                }
                if (!LodPilot.segInBox(ax, az, bx, bz, o[4] + 1.6)) continue;
                soft += 6.0;
                if (hit != 0) continue;
                hit = 1;
            }
            if (hit == 2) {
                return this.rate(x, z, yaw) - 450.0 + (double)(2 * t) - soft;
            }
            if (hit != 1) continue;
            soft += 3.0;
        }
        return this.rate(x, z, yaw) - soft - 0.4 * Math.abs(yawRate);
    }

    private static boolean segInBox(double ax, double az, double bx, double bz, double h) {
        double t0 = 0.0;
        double t1 = 1.0;
        double dx = bx - ax;
        double dz = bz - az;
        for (int axis = 0; axis < 2; ++axis) {
            double d;
            double a = axis == 0 ? ax : az;
            double d2 = d = axis == 0 ? dx : dz;
            if (Math.abs(d) < 1.0E-9) {
                if (!(Math.abs(a) >= h)) continue;
                return false;
            }
            double u1 = (-h - a) / d;
            double u2 = (h - a) / d;
            if (u1 > u2) {
                double tmp = u1;
                u1 = u2;
                u2 = tmp;
            }
            if (!((t0 = Math.max(t0, u1)) > (t1 = Math.min(t1, u2)))) continue;
            return false;
        }
        return true;
    }

    private int hull(class_310 mc, double x, double z, int y) {
        if (!this.probe(mc, x, z, this.curSafety, y)) {
            return 2;
        }
        return this.probe(mc, x, z, this.curSafety + 0.3, y) ? 0 : 1;
    }

    private boolean probe(class_310 mc, double x, double z, double h, int y) {
        for (int i = 0; i < 8; ++i) {
            if (this.free(mc, this.terrain, class_3532.method_15357((double)(x + LX[i] * h)), class_3532.method_15357((double)(z + LZ[i] * h)), y)) continue;
            return false;
        }
        return true;
    }

    private void buildRoute() {
        int n = this.path.size();
        this.rx = new double[n];
        this.rz = new double[n];
        this.rs = new double[n];
        double s = 0.0;
        for (int i = 0; i < n; ++i) {
            this.rx[i] = (double)this.path.get((int)i).x + 0.5;
            this.rz[i] = (double)this.path.get((int)i).z + 0.5;
            if (i > 0) {
                s += Math.hypot(this.rx[i] - this.rx[i - 1], this.rz[i] - this.rz[i - 1]);
            }
            this.rs[i] = s;
        }
    }

    private double rate(double x, double z, double yaw) {
        double p = this.progress(x, z);
        double off = Math.abs(class_3532.method_15393((float)((float)(yaw - this.pYaw))));
        // stronger penalty for being pointed the wrong way – discourages U-turns
        return p - 0.35 * Math.max(0.0, off - 25.0) - 0.6 * Math.max(0.0, off - 80.0);
    }

    private double progress(double px, double pz) {
        int best = 0;
        double bd = Double.MAX_VALUE;
        for (int i = 0; i < this.rx.length; ++i) {
            double dx = this.rx[i] - px;
            double dz = this.rz[i] - pz;
            double d = dx * dx + dz * dz;
            if (!(d < bd)) continue;
            bd = d;
            best = i;
        }
        int i0 = Math.max(0, best - 2);
        int i1 = Math.min(this.rx.length - 1, best + 3);
        this.pYaw = Math.toDegrees(Math.atan2(-(this.rx[i1] - this.rx[i0]), this.rz[i1] - this.rz[i0]));
        double s = this.rs[best];
        if (best == this.rx.length - 1 && best > 0) {
            double dx = this.rx[best] - this.rx[best - 1];
            double dz = this.rz[best] - this.rz[best - 1];
            double l = Math.max(0.001, Math.hypot(dx, dz));
            s += Math.max(0.0, ((px - this.rx[best]) * dx + (pz - this.rz[best]) * dz) / l);
        }
        return s - 0.15 * Math.sqrt(bd);
    }

    private int findIceY(class_310 mc, class_243 pos) {
        int y0 = class_3532.method_15357((double)(pos.field_1351 - 0.5));
        for (int dy = 0; dy <= 2; ++dy) {
            if (!mc.field_1687.method_8320(class_2338.method_49637((double)pos.field_1352, (double)((double)(y0 - dy) + 0.5), (double)pos.field_1350)).method_26164(class_3481.field_15467)) continue;
            return y0 - dy;
        }
        return y0;
    }

    private void draw(WorldRenderContext ctx) {
        if (!this.active || !this.showLine || this.path.size() < 2 || ctx.consumers() == null) {
            return;
        }
        class_4587 stack = ctx.matrixStack();
        class_243 cam = ctx.camera().method_19326();
        class_4588 lines = ctx.consumers().getBuffer(class_1921.method_23594());
        stack.method_22903();
        stack.method_22904(-cam.field_1352, -cam.field_1351, -cam.field_1350);
        class_4587.class_4665 pose = stack.method_23760();
        for (int i = 1; i < this.path.size(); ++i) {
            Node a = this.path.get(i - 1);
            Node b = this.path.get(i);
            float nx = b.x - a.x;
            float nz = b.z - a.z;
            float len = Math.max(0.001f, (float)Math.hypot(nx, nz));
            for (Node n : new Node[]{a, b}) {
                lines.method_56824(pose, (float)n.x + 0.5f, (float)this.lineY, (float)n.z + 0.5f).method_39415(-53200).method_60831(pose, nx / len, 0.0f, nz / len);
            }
        }
        stack.method_22909();
    }

    private static long key(int x, int z) {
        return (long)x << 32 | (long)z & 0xFFFFFFFFL;
    }

    private boolean free(class_310 mc, Long2ByteOpenHashMap cache, int x, int z, int y) {
        long k = LodPilot.key(x, z);
        byte c = cache.get(k);
        if (c == 0) {
            class_2338 ice = new class_2338(x, y, z);
            class_2338 above = ice.method_10084();
            c = (byte)(mc.field_1687.method_8320(ice).method_26164(class_3481.field_15467) && mc.field_1687.method_8320(above).method_26220((class_1922)mc.field_1687, above).method_1110() ? 1 : 2);
            cache.put(k, c);
        }
        return c == 1;
    }

    private double penalty(class_310 mc, Long2ByteOpenHashMap cache, Long2ByteOpenHashMap done, int x, int z, int y) {
        long k = LodPilot.key(x, z);
        if (done.containsKey(k)) {
            return done.get(k);
        }
        byte result = 0;
        block0: for (int r = 1; r <= 3; ++r) {
            for (int ox = -r; ox <= r; ++ox) {
                for (int oz = -r; oz <= r; ++oz) {
                    if (Math.max(Math.abs(ox), Math.abs(oz)) != r || this.free(mc, cache, x + ox, z + oz, y)) continue;
                    result = (byte)(r == 1 ? 14 : (r == 2 ? 6 : 2));
                    break block0;
                }
            }
        }
        done.put(k, result);
        return result;
    }

    private final class Search {
        final class_243 pos;
        final int sx;
        final int sz;
        final int iceY;
        final double fx;
        final double fz;
        final Long2DoubleOpenHashMap best = new Long2DoubleOpenHashMap();
        final PriorityQueue<Node> open = new PriorityQueue<Node>(Comparator.comparingDouble(Node::priority));
        Node result;
        double resultScore = -1.7976931348623157E308;
        int expanded;

        Search(class_243 pos, float yaw, int iceY) {
            this.pos = pos;
            this.iceY = iceY;
            this.sx = class_3532.method_15357((double)pos.field_1352);
            this.sz = class_3532.method_15357((double)pos.field_1350);
            this.fx = -Math.sin(Math.toRadians(yaw));
            this.fz = Math.cos(Math.toRadians(yaw));
            this.best.defaultReturnValue(Double.MAX_VALUE);
            this.result = new Node(this.sx, this.sz, 0.0, 0.0, null);
            this.open.add(this.result);
            this.best.put(LodPilot.key(this.sx, this.sz), 0.0);
        }

        boolean step(class_310 mc, int budget) {
            Long2ByteOpenHashMap cache = LodPilot.this.terrain;
            Long2ByteOpenHashMap penalties = LodPilot.this.penaltyCache;
            int done = 0;
            while (!this.open.isEmpty() && this.expanded < 3200 && done < budget) {
                double score;
                Node n = this.open.poll();
                if (n.cost > this.best.get(LodPilot.key(n.x, n.z))) continue;
                ++this.expanded;
                ++done;
                double dx = (double)n.x + 0.5 - this.pos.field_1352;
                double dz = (double)n.z + 0.5 - this.pos.field_1350;
                double d = score = LodPilot.this.goal == null
                        ? n.len + 0.55 * (dx * this.fx + dz * this.fz)   // stronger forward bias
                        : -Math.hypot(LodPilot.this.goal[0] - n.x, LodPilot.this.goal[1] - n.z);
                if (score > this.resultScore) {
                    this.result = n;
                    this.resultScore = score;
                }
                if (LodPilot.this.goal != null && n.x == LodPilot.this.goal[0] && n.z == LodPilot.this.goal[1]) {
                    this.result = n;
                    return true;
                }
                for (int ox = -1; ox <= 1; ++ox) {
                    for (int oz = -1; oz <= 1; ++oz) {
                        double cost;
                        double tz;
                        double tx;
                        if (ox == 0 && oz == 0) continue;
                        int x = n.x + ox;
                        int z = n.z + oz;
                        if (Math.abs(x - this.sx) > 128 || Math.abs(z - this.sz) > 128 || !LodPilot.this.free(mc, cache, x, z, this.iceY) || ox != 0 && oz != 0 && (!LodPilot.this.free(mc, cache, x, n.z, this.iceY) || !LodPilot.this.free(mc, cache, n.x, z, this.iceY)) || (tx = (double)x + 0.5 - this.pos.field_1352) * this.fx + (tz = (double)z + 0.5 - this.pos.field_1350) * this.fz < -1.5 && (LodPilot.this.goal == null || Math.hypot(tx, tz) < 8.0)) continue;
                        // base movement + wall proximity
                        cost = n.cost + Math.hypot(ox, oz) + LodPilot.this.penalty(mc, cache, penalties, x, z, this.iceY);
                        // extra cost for sharp direction change (helps smoother entry into turns)
                        if (n.parent != null) {
                            int pox = n.x - n.parent.x;
                            int poz = n.z - n.parent.z;
                            // dot product of previous move and this move; negative = reverse-ish
                            double turn = (pox * ox + poz * oz) / (Math.hypot(pox, poz) * Math.hypot(ox, oz) + 1e-6);
                            if (turn < 0.4) cost += 2.2;      // ~70°+
                            if (turn < 0.0) cost += 2.5;       // >90°
                            if (turn < -0.3) cost += 5.0;      // reverse direction
                        }
                        if (!(cost < this.best.get(LodPilot.key(x, z)))) continue;
                        this.best.put(LodPilot.key(x, z), cost);
                        double h = LodPilot.this.goal == null ? 0.0 : Math.hypot(LodPilot.this.goal[0] - x, LodPilot.this.goal[1] - z);
                        this.open.add(new Node(x, z, cost, cost + h, n, n.len + Math.hypot(ox, oz)));
                    }
                }
            }
            return this.open.isEmpty() || this.expanded >= 3200;
        }

        List<Node> build() {
            LinkedList<Node> out = new LinkedList<Node>();
            Node n = this.result;
            while (n != null) {
                out.addFirst(n);
                n = n.parent;
            }
            return new ArrayList<Node>(out);
        }
    }

    private record Node(int x, int z, double cost, double priority, Node parent, double len) {
        Node(int x, int z, double cost, double priority, Node parent) {
            this(x, z, cost, priority, parent, 0.0);
        }
    }
}
