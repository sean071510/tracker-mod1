package dev.zealot;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class CollectionTracker implements ClientModInitializer {
    static class Config {
        LinkedHashSet<String> tracked = new LinkedHashSet<>();
        int x = 5, y = 180, scale = 100, pauseSec = 60, hideSec = 150, color = 0;
        boolean hud = true, rate = true, background = true;
    }

    private static final Pattern SACK_LINE = Pattern.compile("\\+([\\d,]+) (.+?) \\(");
    private static final String[] COLOR_NAMES = {"Aqua", "Green", "Gold", "Purple", "Red", "White"};
    private static final String[] COLORS = {"§b", "§a", "§6", "§d", "§c", "§f"};

    private final Gson gson = new Gson();
    private final Path file = FabricLoader.getInstance().getConfigDir().resolve("collection-tracker.json");
    private Config cfg = new Config();
    private final Map<String, List<String>> categories = new ConcurrentHashMap<>();
    private final Map<String, Long> gained = new HashMap<>();
    private Map<String, Integer> lastInv;
    private long activeMs, lastGain, lastFetch;
    private boolean openGui;

    @Override
    public void onInitializeClient() {
        try {
            if (Files.exists(file)) cfg = Objects.requireNonNullElseGet(gson.fromJson(Files.readString(file), Config.class), Config::new);
        } catch (Exception e) { cfg = new Config(); }

        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> { if (!overlay) chat(msg); });
        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("zealot-tracker", "collections"), (g, d) -> render(g));
        ClientCommandRegistrationCallback.EVENT.register((d, access) -> d.register(ClientCommands.literal("ct")
            .executes(c -> { openGui = true; return 1; })
            .then(ClientCommands.literal("reset").executes(c -> { reset(); return 1; }))));
    }

    private void reset() { gained.clear(); activeMs = lastGain = 0; }

    private void save() {
        try { Files.writeString(file, gson.toJson(cfg)); } catch (Exception ignored) { }
    }

    private void tick(Minecraft mc) {
        if (openGui) { openGui = false; mc.gui.setScreen(new Menu()); }
        if (mc.player == null) { lastInv = null; return; }
        if (categories.isEmpty() && System.currentTimeMillis() - lastFetch > 60_000) fetch();
        // Ignore changes while a chest, bazaar or storage menu is open
        if (mc.player.containerMenu != mc.player.inventoryMenu) { lastInv = null; return; }

        Map<String, Integer> counts = new HashMap<>();
        var inv = mc.player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) count(counts, inv.getItem(i));
        count(counts, mc.player.containerMenu.getCarried());
        if (lastInv != null) {
            for (String name : cfg.tracked) {
                String key = name.toLowerCase(Locale.ROOT);
                int diff = counts.getOrDefault(key, 0) - lastInv.getOrDefault(key, 0);
                if (diff > 0) gain(name, diff);
            }
        }
        lastInv = counts;
    }

    private static String clean(String s) { return s.replaceAll("§.", "").trim(); }

    private static void count(Map<String, Integer> counts, ItemStack stack) {
        if (!stack.isEmpty())
            counts.merge(clean(stack.getHoverName().getString()).toLowerCase(Locale.ROOT), stack.getCount(), Integer::sum);
    }

    private void gain(String name, long amount) {
        long now = System.currentTimeMillis();
        // Only time between gains that are close together counts, so breaks are left out
        if (lastGain != 0 && now - lastGain < cfg.pauseSec * 1000L) activeMs += now - lastGain;
        lastGain = now;
        gained.merge(name, amount, Long::sum);
    }

    private void chat(Component msg) {
        if (!clean(msg.getString()).startsWith("[Sacks]")) return;
        Set<String> hovers = new HashSet<>();
        collect(msg, hovers);
        for (String hover : hovers) {
            Matcher m = SACK_LINE.matcher(clean(hover));
            while (m.find()) {
                for (String name : cfg.tracked) {
                    if (name.equalsIgnoreCase(m.group(2).trim())) gain(name, Long.parseLong(m.group(1).replace(",", "")));
                }
            }
        }
    }

    private static void collect(Component c, Set<String> out) {
        if (c.getStyle().getHoverEvent() instanceof HoverEvent.ShowText show) out.add(show.value().getString());
        for (Component child : c.getSiblings()) collect(child, out);
    }

    private void fetch() {
        lastFetch = System.currentTimeMillis();
        var request = HttpRequest.newBuilder(URI.create("https://api.hypixel.net/v2/resources/skyblock/collections")).build();
        HttpClient.newHttpClient().sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenAccept(res -> {
            if (res.statusCode() != 200) return;
            JsonObject all = JsonParser.parseString(res.body()).getAsJsonObject().getAsJsonObject("collections");
            for (var category : all.entrySet()) {
                JsonObject data = category.getValue().getAsJsonObject();
                List<String> names = new ArrayList<>();
                for (Map.Entry<String, JsonElement> item : data.getAsJsonObject("items").entrySet())
                    names.add(item.getValue().getAsJsonObject().get("name").getAsString());
                Collections.sort(names);
                categories.put(data.get("name").getAsString(), names);
            }
        }).exceptionally(e -> null);
    }

    private void render(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        if (!cfg.hud || mc.player == null || cfg.tracked.isEmpty() || lastGain == 0) return;
        long idle = System.currentTimeMillis() - lastGain;
        if (idle > cfg.hideSec * 1000L) return;
        boolean paused = idle >= cfg.pauseSec * 1000L;
        long time = activeMs + (paused ? 0 : idle);

        List<String> lines = new ArrayList<>();
        lines.add(COLORS[cfg.color] + "§lCollections" + (paused ? " §e(paused)" : ""));
        long secs = time / 1000;
        lines.add(String.format("§7Time %d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60));
        for (String name : cfg.tracked) {
            long n = gained.getOrDefault(name, 0L);
            String line = "§f" + name + ": " + COLORS[cfg.color] + String.format("%,d", n);
            if (cfg.rate && time > 30_000) line += String.format(" §7(%,.0f/hr)", n * 3_600_000.0 / time);
            lines.add(line);
        }

        int width = 0;
        for (String line : lines) width = Math.max(width, mc.font.width(line));
        float s = cfg.scale / 100f;
        g.pose().pushMatrix();
        g.pose().translate(cfg.x, cfg.y);
        g.pose().scale(s);
        if (cfg.background) g.fill(-3, -3, width + 3, lines.size() * 10 + 2, 0x90000000);
        for (int i = 0; i < lines.size(); i++) g.text(mc.font, lines.get(i), 0, i * 10, 0xFFFFFFFF, true);
        g.pose().popMatrix();
    }

    class Menu extends Screen {
        private String tab = "Farming";
        private int page;
        private EditBox input;

        Menu() { super(Component.literal("Collection Tracker")); }

        private void button(String label, int x, int y, int w, Runnable action) {
            addRenderableWidget(Button.builder(Component.literal(label), b -> action.run()).bounds(x, y, w, 18).build());
        }

        private void change(Runnable action) { action.run(); save(); rebuildWidgets(); }

        @Override
        protected void init() {
            List<String> tabs = new ArrayList<>(categories.keySet());
            Collections.sort(tabs);
            tabs.add("Tracked");
            tabs.add("Settings");
            if (!tabs.contains(tab)) tab = tabs.get(0);
            int left = width / 2 - 190, top = 40;
            for (int i = 0; i < tabs.size(); i++) {
                String t = tabs.get(i);
                button((t.equals(tab) ? "§b" : "") + t, left, top + i * 20, 80, () -> change(() -> { tab = t; page = 0; }));
            }
            if (tab.equals("Settings")) settings(left + 90, top); else items(left + 90, top);
        }

        private void items(int x, int top) {
            List<String> names = new ArrayList<>(tab.equals("Tracked") ? cfg.tracked : categories.getOrDefault(tab, List.of()));
            int rows = Math.max(1, (height - top - 60) / 20), per = rows * 2;
            int pages = Math.max(1, (names.size() + per - 1) / per);
            page = Math.min(page, pages - 1);
            for (int i = page * per; i < Math.min(names.size(), (page + 1) * per); i++) {
                String name = names.get(i);
                int slot = i - page * per;
                button((cfg.tracked.contains(name) ? "§a✔ " : "§7") + name, x + (slot / rows) * 147, top + (slot % rows) * 20, 144,
                    () -> change(() -> { if (!cfg.tracked.remove(name)) cfg.tracked.add(name); }));
            }
            int bottom = height - 50;
            if (pages > 1) {
                button("<", x, bottom, 20, () -> change(() -> page = Math.max(0, page - 1)));
                button(">", x + 22, bottom, 20, () -> change(() -> page++));
            }
            input = new EditBox(font, x + 50, bottom, 160, 18, Component.literal("Any item name"));
            addRenderableWidget(input);
            button("Add item", x + 214, bottom, 77, () -> {
                String name = input.getValue().trim();
                if (!name.isEmpty()) change(() -> cfg.tracked.add(name));
            });
        }

        private void stepper(String label, int x, int y, int value, int step, int min, java.util.function.IntConsumer set) {
            button("-", x, y, 20, () -> change(() -> set.accept(Math.max(min, value - step))));
            button(label + ": " + value, x + 22, y, 140, () -> { });
            button("+", x + 164, y, 20, () -> change(() -> set.accept(value + step)));
        }

        private void settings(int x, int y) {
            stepper("Position X", x, y, cfg.x, 10, 0, v -> cfg.x = v);
            stepper("Position Y", x, y + 20, cfg.y, 10, 0, v -> cfg.y = v);
            stepper("Size %", x, y + 40, cfg.scale, 10, 50, v -> cfg.scale = v);
            stepper("Pause after (s)", x, y + 60, cfg.pauseSec, 10, 10, v -> cfg.pauseSec = v);
            stepper("Hide after (s)", x, y + 80, cfg.hideSec, 10, 10, v -> cfg.hideSec = v);
            button("Color: " + COLOR_NAMES[cfg.color], x, y + 100, 184, () -> change(() -> cfg.color = (cfg.color + 1) % COLORS.length));
            button("Overlay: " + (cfg.hud ? "On" : "Off"), x, y + 120, 184, () -> change(() -> cfg.hud = !cfg.hud));
            button("Per hour: " + (cfg.rate ? "On" : "Off"), x, y + 140, 184, () -> change(() -> cfg.rate = !cfg.rate));
            button("Background: " + (cfg.background ? "On" : "Off"), x, y + 160, 184, () -> change(() -> cfg.background = !cfg.background));
            button("Reset session", x, y + 180, 184, CollectionTracker.this::reset);
        }

        @Override
        public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            super.extractRenderState(g, mouseX, mouseY, delta);
            g.text(font, "§b§lCollection Tracker", width / 2 - 190, 24, 0xFFFFFFFF, true);
        }

        @Override
        public boolean isPauseScreen() { return false; }
    }
}
