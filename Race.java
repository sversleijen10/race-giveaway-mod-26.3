package race;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;

import javax.net.ssl.SSLSocketFactory;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** Twitch chat F1 race. Draws on your screen only; never sends anything to the server. */
public class Race implements ClientModInitializer {
    private static final Pattern JOIN = Pattern.compile(
        "^:(\\w+)!\\S+ PRIVMSG #\\w+ :!join (\\.?\\w{3,16})(?:\\s.*)?$", Pattern.CASE_INSENSITIVE);
    private static final String[] TRACKS = {"Oval Speedway", "Figure Eight", "Tri Turbo", "Serpent", "Box Circuit"};
    private static final int LAPS = 3;
    private static final double CRASH_CHANCE = 0.015; // per bump between two cars

    private static class Car {
        String name;
        double progress, speed, target, nextChange;
        float lane;
        long crashed;
        boolean boomed;
    }

    private enum State { IDLE, ENTRY, RACE, DONE }
    private State state = State.IDLE;
    private final Map<String, String> entries = new LinkedHashMap<>(); // twitch user -> MC name
    private final List<Car> cars = new ArrayList<>();
    private final Set<String> touching = new HashSet<>();
    private final Random random = new Random();
    private String reward = "";
    private int track, lastTick;
    private long raceStart, lastFrame, doneAt;
    private Car winner;
    private volatile Socket socket;

    @Override
    public void onInitializeClient() {
        ClientCommandRegistrationCallback.EVENT.register((d, ctx) -> d.register(ClientCommands.literal("race")
            .then(ClientCommands.literal("connect")
                .then(ClientCommands.argument("channel", StringArgumentType.word()).executes(c -> {
                    connect(StringArgumentType.getString(c, "channel").toLowerCase(Locale.ROOT));
                    return 1;
                })))));
        KeyMapping key = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "Open race menu", InputConstants.Type.KEYBOARD, InputConstants.KEY_0, KeyMapping.Category.MISC));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (key.consumeClick())
                if (mc.gui.screen() == null) mc.gui.setScreen(new Menu());
        });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("chatrace", "race"), (g, delta) -> draw(g));
    }

    private static void notice(String text) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) mc.player.sendSystemMessage(Component.literal("[Race] " + text));
        });
    }

    private void sound(SoundEvent event, float pitch) {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(event, pitch));
    }

    private void connect(String channel) {
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        Thread t = new Thread(() -> {
            try (Socket s = SSLSocketFactory.getDefault().createSocket("irc.chat.twitch.tv", 6697)) {
                socket = s;
                var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                var out = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8), true);
                out.print("NICK justinfan" + (10000 + new Random().nextInt(80000)) + "\r\nJOIN #" + channel + "\r\n");
                out.flush();
                notice("Listening to " + channel);
                String line;
                while ((line = in.readLine()) != null) {
                    if (line.startsWith("PING")) {
                        out.print("PONG :tmi.twitch.tv\r\n");
                        out.flush();
                        continue;
                    }
                    Matcher m = JOIN.matcher(line);
                    if (!m.matches()) continue;
                    String user = m.group(1), name = m.group(2);
                    Minecraft.getInstance().execute(() -> {
                        if (state == State.ENTRY && entries.values().stream().noneMatch(name::equalsIgnoreCase)
                                && entries.putIfAbsent(user, name) == null)
                            sound(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.2f);
                    });
                }
                if (socket == s) notice("Twitch disconnected. Use /race connect again.");
            } catch (IOException e) {
                if (socket == null || !socket.isClosed()) notice("Twitch error: " + e.getMessage());
            }
        }, "race-twitch");
        t.setDaemon(true);
        t.start();
    }

    private boolean play() {
        if (state != State.ENTRY || entries.isEmpty()) return false;
        cars.clear();
        touching.clear();
        for (String name : entries.values()) {
            Car c = new Car(); // every car gets the same rules, so everyone has the same chance
            c.name = name;
            c.lane = random.nextFloat() * 14 - 7;
            cars.add(c);
        }
        raceStart = lastFrame = System.currentTimeMillis();
        lastTick = -1;
        winner = null;
        state = State.RACE;
        return true;
    }

    /** Point on a track for u in 0..1; x and y are in -1..1. */
    private double[] point(double u) {
        double a = u * Math.PI * 2, x = Math.cos(a), y = Math.sin(a);
        if (track == 1) return new double[]{Math.sin(a), Math.sin(2 * a) * 0.8};
        if (track == 2 || track == 3) {
            double r = track == 2 ? 0.82 + 0.18 * Math.cos(3 * a) : 0.86 + 0.14 * Math.sin(6 * a);
            return new double[]{x * r, y * r};
        }
        if (track == 4) return new double[]{Math.signum(x) * Math.sqrt(Math.sqrt(Math.abs(x))),
                                            Math.signum(y) * Math.sqrt(Math.sqrt(Math.abs(y)))};
        return new double[]{x, y};
    }

    private void step(long now, double dt) {
        double time = (now - raceStart) / 1000.0 - 3; // 3 second countdown
        if (time < 0) return;
        for (Car c : cars) {
            if (c.crashed != 0) continue;
            if (time >= c.nextChange) {
                c.target = 0.07 + random.nextDouble() * 0.04; // laps per second
                c.nextChange = time + 0.4 + random.nextDouble();
            }
            c.speed += (c.target - c.speed) * Math.min(1, dt * 3);
            c.progress += c.speed * dt;
            c.lane = Math.max(-7, Math.min(7, c.lane + (float) ((random.nextDouble() - 0.5) * dt * 30)));
        }
        for (int i = 0; i < cars.size(); i++) {
            for (int j = i + 1; j < cars.size(); j++) {
                Car a = cars.get(i), b = cars.get(j);
                if (a.crashed != 0 || b.crashed != 0) continue;
                String pair = i + ":" + j;
                double gap = Math.abs(a.progress % 1 - b.progress % 1);
                if (gap > 0.012 || Math.abs(a.lane - b.lane) > 6) {
                    touching.remove(pair);
                    continue;
                }
                long running = cars.stream().filter(c -> c.crashed == 0).count();
                // only on a new bump, after the start, and always leaving a car to win
                if (touching.add(pair) && time > 2 && running > 2 && random.nextDouble() < CRASH_CHANCE)
                    a.crashed = b.crashed = now;
            }
        }
        for (Car c : cars)
            if (c.crashed == 0 && c.progress >= LAPS && (winner == null || c.progress > winner.progress)) winner = c;
        if (winner != null) {
            state = State.DONE;
            doneAt = now;
            sound(SoundEvents.UI_TOAST_CHALLENGE_COMPLETE, 1f);
        }
    }

    private void drawCar(GuiGraphicsExtractor g, Car c, int alpha) {
        int a = alpha << 24;
        int color = a | ((c.name.hashCode() & 0x9F9F9F) + 0x505050);
        g.fill(-9, -5, -7, 5, color);                 // rear wing
        g.fill(-7, -6, -3, -3, a | 0x101010);         // wheels
        g.fill(-7, 3, -3, 6, a | 0x101010);
        g.fill(3, -5, 6, -3, a | 0x101010);
        g.fill(3, 3, 6, 5, a | 0x101010);
        g.fill(-7, -3, 2, 3, color);                  // body
        g.fill(2, -1, 9, 1, color);                   // nose
        g.fill(8, -4, 10, 4, color);                  // front wing
        g.fill(-3, -1, 0, 1, a | 0xFFFFFF);           // helmet
    }

    private void draw(GuiGraphicsExtractor g) {
        if (state == State.IDLE) return;
        var font = Minecraft.getInstance().font;
        long now = System.currentTimeMillis();
        if (state == State.ENTRY) {
            List<String> names = new ArrayList<>(entries.values());
            int x = g.guiWidth() - 156;
            g.fill(x, 6, x + 150, 96, 0xE0180B2B);
            g.fill(x, 6, x + 150, 8, 0xFFFF3040);
            g.text(font, TRACKS[track] + " (" + names.size() + ")", x + 6, 13, 0xFFFF6070);
            g.text(font, font.plainSubstrByWidth("Win: " + reward, 138), x + 6, 25, 0xFFFFD040);
            g.text(font, "!join <username>", x + 6, 37, 0xFFA0A0B0);
            for (int i = Math.max(0, names.size() - 3), row = 0; i < names.size(); i++, row++)
                g.text(font, names.get(i), x + 6, 52 + row * 13, 0xFFFFFFFF);
            return;
        }
        double dt = Math.min(0.05, (now - lastFrame) / 1000.0);
        lastFrame = now;
        if (state == State.RACE) step(now, dt);

        int cx = g.guiWidth() / 2, cy = g.guiHeight() / 2 + 8;
        int rx = (int) (g.guiWidth() * 0.36), ry = (int) (g.guiHeight() * 0.33);
        g.fill(cx - rx - 30, cy - ry - 40, cx + rx + 30, cy + ry + 24, 0xF0143018);
        for (int pass = 0; pass < 2; pass++) // white edge first, then the road
            for (int i = 0; i < 500; i++) {
                double[] p = point(i / 500.0);
                int x = cx + (int) (p[0] * rx), y = cy + (int) (p[1] * ry), r = pass == 0 ? 15 : 13;
                g.fill(x - r, y - r, x + r, y + r, pass == 0 ? 0xFFE0E0E0 : 0xFF40404A);
            }
        double[] s = point(0);
        for (int i = -12; i < 12; i += 4) // checkered start line
            for (int k = 0; k < 2; k++)
                g.fill(cx + (int) (s[0] * rx) + i, cy + (int) (s[1] * ry) + k * 4,
                    cx + (int) (s[0] * rx) + i + 4, cy + (int) (s[1] * ry) + k * 4 + 4,
                    ((i / 4 + k) & 1) == 0 ? 0xFFFFFFFF : 0xFF000000);

        for (Car c : cars) {
            double u = c.progress % 1;
            double[] p = point(u), q = point((u + 0.004) % 1);
            float angle = (float) Math.atan2((q[1] - p[1]) * ry, (q[0] - p[0]) * rx);
            float x = cx + (float) (p[0] * rx) - (float) Math.sin(angle) * c.lane;
            float y = cy + (float) (p[1] * ry) + (float) Math.cos(angle) * c.lane;
            long age = c.crashed == 0 ? -1 : now - c.crashed;
            if (age > 2000) continue;
            if (age >= 0) angle += age / 60f; // spin out
            if (age > 600 && !c.boomed) {
                c.boomed = true;
                sound(SoundEvents.GENERIC_EXPLODE.value(), 1.2f);
            }
            int alpha = age > 600 ? Math.max(4, 255 - (int) ((age - 600) * 255 / 1400)) : 255;
            g.pose().pushMatrix();
            g.pose().translate(x, y);
            g.pose().rotate(angle);
            drawCar(g, c, alpha);
            g.pose().popMatrix();
            if (age > 600) { // explosion
                for (int k = 0; k < 14; k++) {
                    double dir = k * Math.PI / 7, far = (age - 600) / 40.0 * (k % 2 == 0 ? 1 : 0.6);
                    int ex = (int) (x + Math.cos(dir) * far), ey = (int) (y + Math.sin(dir) * far);
                    g.fill(ex - 3, ey - 3, ex + 3, ey + 3, alpha << 24 | (k % 3 == 0 ? 0xFFE040 : 0xFF5020));
                }
            } else {
                g.centeredText(font, c.name, (int) x, (int) y - 17, 0xFFFFFFFF);
            }
        }

        g.text(font, TRACKS[track] + "  -  win: " + reward, cx - rx - 22, cy - ry - 34, 0xFFFFD040);
        List<Car> order = new ArrayList<>(cars);
        order.removeIf(c -> c.crashed != 0);
        order.sort((a, b) -> Double.compare(b.progress, a.progress));
        // leaderboard: in the middle, moved up on Figure Eight so it doesn't cover the crossing
        int bx = cx - 75, by = track == 1 ? cy - ry - 4 : cy - 34;
        boolean pulse = now / 400 % 2 == 0;
        g.fill(bx - 2, by - 2, bx + 152, by + 72, pulse ? 0xFFFF3040 : 0xFFB01828);
        g.fill(bx, by, bx + 150, by + 70, 0xF2100814);
        g.fillGradient(bx, by, bx + 150, by + 14, 0xFFE11D48, 0xFF7F0F28);
        for (int i = 0; i < 10; i++) // checkered flag strip
            for (int k = 0; k < 2; k++)
                g.fill(bx + 128 + i * 2, by + 3 + k * 4, bx + 130 + i * 2, by + 7 + k * 4,
                    (i + k) % 2 == 0 ? 0xFFFFFFFF : 0xFF000000);
        g.text(font, "LEADERBOARD", bx + 6, by + 3, 0xFFFFFFFF);
        int[] medals = {0xFFFFD040, 0xFFD0D8E0, 0xFFD08840};
        for (int i = 0; i < Math.min(3, order.size()); i++) {
            Car c = order.get(i);
            int row = by + 17 + i * 18;
            g.fill(bx + 3, row, bx + 147, row + 16, i == 0 ? 0x60FFD040 : 0x30FFFFFF);
            g.fill(bx + 5, row + 2, bx + 17, row + 14, medals[i]);
            g.centeredText(font, "" + (i + 1), bx + 11, row + 4, 0xFF000000);
            g.fill(bx + 20, row + 2, bx + 23, row + 14, 0xFF000000 | ((c.name.hashCode() & 0x9F9F9F) + 0x505050));
            g.text(font, font.plainSubstrByWidth(c.name, 88), bx + 27, row + 3, 0xFFFFFFFF);
            g.text(font, "L" + Math.min(LAPS, (int) c.progress + 1), bx + 131, row + 3, 0xFFA0F0A0);
            g.fill(bx + 27, row + 13, bx + 127, row + 15, 0x60000000);
            g.fill(bx + 27, row + 13, bx + 27 + (int) (100 * Math.min(1, c.progress / LAPS)), row + 15, medals[i]);
        }

        double t = (now - raceStart) / 1000.0;
        if (state == State.RACE && t < 3.7) {
            if ((int) t != lastTick) {
                lastTick = (int) t;
                sound(SoundEvents.NOTE_BLOCK_PLING.value(), t < 3 ? 1f : 2f);
            }
            g.pose().pushMatrix();
            g.pose().translate(cx, cy + 30);
            g.pose().scale(4, 4);
            g.centeredText(font, t < 3 ? "" + (3 - (int) t) : "GO!", 0, -4, 0xFFFF4060);
            g.pose().popMatrix();
        }
        if (state == State.DONE) {
            g.fill(cx - 110, cy - 28, cx + 110, cy + 32, 0xF0000000);
            g.centeredText(font, "WINNER: " + winner.name, cx, cy - 16, 0xFF55FF55);
            g.centeredText(font, "Reward: " + reward, cx, cy + 4, 0xFFFFD040);
            int[] colors = {0xFFFF3040, 0xFFFFD040, 0xFF55FF88, 0xFF40C0FF, 0xFFC084FC, 0xFFFFFFFF};
            int fall = g.guiHeight() + 20;
            for (int i = 0; i < 160; i++) { // confetti over the whole screen
                int fx = (i * 97) % g.guiWidth() + (int) (Math.sin((now + i * 300) / 250.0) * 6);
                int fy = (int) (((now - doneAt) / (6 + i % 6) + i * 53) % fall) - 10;
                boolean flip = (now / 120 + i) % 2 == 0; // makes the pieces flutter
                g.fill(fx, fy, fx + (flip ? 4 : 2), fy + (flip ? 3 : 6), colors[i % colors.length]);
            }
            if (now - doneAt > 8000) state = State.IDLE;
        }
    }

    private class Menu extends Screen {
        private EditBox box;
        private String error = "";
        private int x, y;
        private final long opened = System.currentTimeMillis();

        Menu() {
            super(Component.literal("Race"));
        }

        @Override
        protected void init() {
            x = width / 2 - 120;
            y = height / 2 - 115;
            box = addRenderableWidget(new EditBox(font, x + 20, y + 147, 200, 12, Component.literal("Reward")));
            box.setBordered(false);
            box.setMaxLength(40);
            box.setValue(reward);
        }

        private int fade(int color) {
            float t = Math.min(1f, (System.currentTimeMillis() - opened) / 300f);
            return Math.max(4, (int) ((color >>> 24) * t)) << 24 | (color & 0xFFFFFF);
        }

        private boolean over(double mx, double my, int by, int h) {
            return mx >= x + 16 && mx < x + 224 && my >= by && my < by + h;
        }

        private void button(GuiGraphicsExtractor g, String text, int by, int h, boolean on, int mx, int my) {
            int color = on ? 0xFFE11D48 : over(mx, my, by, h) ? 0xFF7A2040 : 0xFF2A1430;
            g.fill(x + 16, by, x + 224, by + h, fade(color));
            g.centeredText(font, text, width / 2, by + (h - 8) / 2, fade(0xFFFFFFFF));
        }

        @Override
        public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float delta) {
            g.fill(0, 0, width, height, fade(0xB0080010));
            g.fill(x, y, x + 240, y + 230, fade(0xF4160A1E));
            g.fill(x, y, x + 240, y + 3, fade(0xFFFF3040));
            g.fill(x + 16, y + 141, x + 224, y + 161, fade(0xFF000000));
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            box.setTextColor(fade(0xFFFFFFFF));
            super.extractRenderState(g, mx, my, delta);
            g.centeredText(font, "F1 CHAT RACE", width / 2, y + 9, fade(0xFFFFFFFF));
            for (int i = 0; i < TRACKS.length; i++)
                button(g, TRACKS[i], y + 24 + i * 20, 17, track == i, mx, my);
            g.text(font, "REWARD", x + 16, y + 129, fade(0xFFFFD040));
            button(g, state == State.ENTRY ? "PLAY (" + entries.size() + " joined)" : "START", y + 172, 24, true, mx, my);
            button(g, "Stop race", y + 201, 16, false, mx, my);
            g.centeredText(font, error, width / 2, y + 219, fade(0xFFFF7A9A));
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            double mx = event.x(), my = event.y();
            for (int i = 0; i < TRACKS.length; i++)
                if (over(mx, my, y + 24 + i * 20, 17)) {
                    if (state == State.RACE || state == State.DONE) error = "Wait until the race ends";
                    else track = i;
                    return true;
                }
            if (over(mx, my, y + 172, 24)) {
                if (state == State.ENTRY) {
                    reward = box.getValue().trim();
                    if (play()) onClose();
                    else error = "Nobody has joined yet";
                } else if (box.getValue().isBlank()) {
                    error = "Type a reward first";
                } else {
                    reward = box.getValue().trim();
                    entries.clear();
                    state = State.ENTRY;
                    onClose();
                }
                return true;
            }
            if (over(mx, my, y + 201, 16)) {
                state = State.IDLE;
                onClose();
                return true;
            }
            return super.mouseClicked(event, doubleClick);
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }
}
