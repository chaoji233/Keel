package dev.keel.legacy;

import dev.keel.core.config.ConfigEditor;
import dev.keel.core.config.ConfigMessage;
import dev.keel.core.config.ConfigMessage.Action;
import dev.keel.core.config.ConfigOption;
import dev.keel.core.config.ConfigOption.Side;
import dev.keel.core.config.ConfigService;
import dev.keel.core.log.KeelLog;
import io.netty.channel.Channel;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static dev.keel.core.config.ConfigEditor.id;

/** Production-name adapter for GuiScreen (LWJGL 2) and Screen (GLFW). */
//? if launchwrapper {
/*public final class LegacyConfigScreen extends net.minecraft.client.gui.GuiScreen {
*///?} else if fabric {
/*public final class LegacyConfigScreen extends net.minecraft.class_437 {
*///?} else {
public final class LegacyConfigScreen extends net.minecraft.client.gui.screen.Screen {
//?}
    private final Object game, font;
    private final LegacyPanel panel;
    private final Method display;
    private final ConfigService local;
    private final Channel server;
    private final List<Control> controls = new ArrayList<>();
    private ConfigEditor editor;
    private Object pose;
    private int mouseX, mouseY, first, lines;
    private ConfigOption editing;
    private boolean searching, confirm, selectAll, opening;

    LegacyConfigScreen(Object game, Object font, LegacyPanel panel, Object host) throws ReflectiveOperationException {
        //? if fabric {
        /*super(new net.minecraft.class_2585(panel.get("keel.config.title")));
        *///?} else if !launchwrapper {
        super(new net.minecraft.util.text.StringTextComponent(panel.get("keel.config.title")));
        //?}
        this.game = game;
        this.font = font;
        this.panel = panel;
        //? if fabric {
        /*display = game.getClass().getMethod("method_1507", getClass().getSuperclass());
        *///?} else {
        display = game.getClass().getMethod("func_147108_a", getClass().getSuperclass());
        //?}
        server = host == null ? StreamTotals.clientChannel : null;
        local = LegacyNetwork.service(host);
        editor = new ConfigEditor(local, panel::get, host != null, null);
    }

    void open() throws ReflectiveOperationException {
        display.invoke(game, this);
        if (server == null) return;
        LegacyPackets packets = StreamTotals.of(server);
        if (packets == null) return;
        packets.config.poll();
        opening = true;
        LegacyConfigChannel.send(server, false, ConfigMessage.empty(Action.OPEN));
    }

    private void update() {
        editor.tick();
        if (server == null || server != StreamTotals.clientChannel) return;
        LegacyPackets packets = StreamTotals.of(server);
        ConfigMessage message = packets == null ? null : packets.config.poll();
        if (message == null) return;
        if (opening && (message.action == Action.FAILED || message.action == Action.OPEN && !message.values.isEmpty())
                && !editor.dirty()) {
            editor = new ConfigEditor(local, panel::get, false, message);
            focusNone();
            first = 0;
        } else editor.receive(message);
        opening = false;
    }

    private void close() {
        if (editor.busy()) return;
        if (!confirm && editor.dirty()) {
            confirm = true;
            focusNone();
            return;
        }
        try {
            display.invoke(game, new Object[]{null});
        } catch (ReflectiveOperationException error) {
            KeelLog.error("Could not close Keel settings", error);
        }
    }

    //? if launchwrapper {
    /*public void func_73863_a(int x, int y, float delta) { render(null, field_146294_l, field_146295_m, x, y); }
    public boolean func_73868_f() { return false; }
    public void func_73876_c() { update(); }
    public void func_73864_a(int x, int y, int button) { click(x, y, button); }
    public void func_73869_a(char c, int code) {
        if (code == 1 || code == 14 || code == 28) key(code == 1 ? 256 : code == 14 ? 259 : 257);
        else type(c);
    }
    *///?} else if fabric {
    /*public void method_25394(net.minecraft.class_4587 stack, int x, int y, float delta) {
        render(stack, field_22789, field_22790, x, y);
    }
    public boolean method_25421() { return false; }
    public void method_25393() { update(); }
    public boolean method_25402(double x, double y, int button) { return click((int) x, (int) y, button); }
    public boolean method_25404(int code, int scan, int mods) { return key(code); }
    public boolean method_25400(char c, int mods) { return type(c); }
    public boolean method_25401(double x, double y, double amount) { return scroll(amount); }
    *///?} else {
    public void func_230430_a_(com.mojang.blaze3d.matrix.MatrixStack stack, int x, int y, float delta) {
        render(stack, field_230708_k_, field_230709_l_, x, y);
    }
    public boolean func_231177_au__() { return false; }
    public void func_231023_e_() { update(); }
    public boolean func_231044_a_(double x, double y, int button) { return click((int) x, (int) y, button); }
    public boolean func_231046_a_(int code, int scan, int mods) { return key(code); }
    public boolean func_231042_a_(char c, int mods) { return type(c); }
    public boolean func_231043_a_(double x, double y, double amount) { return scroll(amount); }
    //?}

    private void focusNone() {
        searching = selectAll = false;
        editing = null;
    }

    private boolean scroll(double amount) {
        if (confirm) return false;
        first += amount < 0 ? lines : -lines;
        focusNone();
        return true;
    }

    private boolean key(int code) {
        if (code == 256) {
            if (confirm) confirm = false;
            else close();
        } else if (code == 257) focusNone();
        else if (code == 259) return type('\b');
        else return false;
        return true;
    }

    private boolean type(char c) {
        if (editor.busy() || (!searching && editing == null) || (c < 32 && c != '\b')) return false;
        String value = searching ? editor.query() : editor.value(editing);
        if (selectAll) value = "";
        selectAll = false;
        int max = searching ? 100 : ConfigEditor.inputLength(editing);
        if (c == '\b') value = value.substring(0, Math.max(0, value.length() - 1));
        else if (value.length() < max) value += c;
        if (searching) {
            first = 0;
            editor.filter(editor.group(), value);
        } else editor.edit(editing, value);
        return true;
    }

    private boolean click(int x, int y, int button) {
        if (button != 0) return false;
        focusNone();
        opening = false;
        for (Control control : controls) {
            if (control.hit(x, y)) {
                control.action.run();
                controls.clear();
                return true;
            }
        }
        return false;
    }

    private static final class Control {
        final int x, y, width;
        final Runnable action;
        Control(int x, int y, int width, Runnable action) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.action = action;
        }

        boolean hit(int mx, int my) { return mx >= x && my >= y && mx < x + width && my < y + 20; }
    }

    private void rect(int x, int y, int w, int h, int color) throws Throwable {
        panel.rectangle(pose, x, y, x + w, y + h, color);
    }

    private void label(String text, int x, int y, int color) throws Throwable {
        panel.text(pose, font, text, x, y, color);
    }

    private void center(String text, int x, int y, int color) throws Throwable {
        label(text, x - panel.pixels(text) / 2, y, color);
    }

    private String clip(String value, int width, boolean tail) {
        if (panel.pixels(value) <= width) return value;
        int low = 0, high = value.length();
        while (low < high) {
            int n = (low + high + 1) / 2;
            String part = tail ? value.substring(value.length() - n) : value.substring(0, n);
            if (panel.pixels(part) <= width - 9) low = n;
            else high = n - 1;
        }
        return tail ? "..." + value.substring(value.length() - low) : value.substring(0, low) + "...";
    }

    private void button(int x, int y, int w, String value, boolean active, Runnable action) throws Throwable {
        Control control = new Control(x, y, w, action);
        if (active) controls.add(control);
        boolean hover = active && control.hit(mouseX, mouseY);
        rect(x, y, w, 20, 0xff000000);
        rect(x + 1, y + 1, w - 2, 18, hover ? 0xffb1b8ec : active ? 0xff999999 : 0xff555555);
        rect(x + 2, y + 2, w - 4, 16, hover ? 0xff6975b0 : active ? 0xff676767 : 0xff333333);
        rect(x + 1, y + 17, w - 2, 2, 0x66000000);
        center(clip(value, w - 6, false), x + w / 2, y + 6, hover ? 0xffffa0 : active ? 0xffffff : 0xaaaaaa);
    }

    private void input(int x, int y, int w, String value, boolean focused, Runnable action) throws Throwable {
        if (!editor.busy()) controls.add(new Control(x, y, w, action));
        rect(x, y, w, 20, focused ? 0xffffffff : 0xff999999);
        rect(x + 1, y + 1, w - 2, 18, focused && selectAll ? 0xff284080 : 0xff000000);
        label(clip(value + (focused ? "_" : ""), w - 8, true), x + 4, y + 6, 0xeeeeee);
    }

    private void render(Object stack, int w, int h, int mx, int my) {
        pose = stack;
        mouseX = mx;
        mouseY = my;
        controls.clear();
        panel.font(font);
        try {
            rect(0, 0, w, h, 0xb0101010);
            int width = Math.min(372, w - 24);
            int left = (w - width) / 2;
            if (confirm) {
                center(editor.text("discard"), w / 2, h / 2 - 25, 0xffffff);
                button(w / 2 - 104, h / 2, 100, panel.get("gui.yes"), true, this::close);
                button(w / 2 + 4, h / 2, 100, panel.get("gui.no"), true, () -> confirm = false);
                return;
            }
            if (editor.tabs()) {
                for (Side side : new Side[]{Side.SERVER, Side.CLIENT}) {
                    int x = left + (side == Side.SERVER ? 0 : width / 2 + 2);
                    button(x, 4, width / 2 - 2, editor.text(id(side)), editor.scope() != side && !editor.busy(),
                            () -> { if (editor.select(side)) first = 0; });
                }
            } else center(editor.text(id(editor.scope())), w / 2, 10, 0xffffff);
            int half = width / 2;
            button(left, 28, half - 2, editor.text("filter") + "  " + editor.text(editor.group()), true, () -> {
                List<String> groups = editor.groups();
                editor.filter(groups.get((groups.indexOf(editor.group()) + 1) % groups.size()), editor.query());
                first = 0;
            });
            input(left + half + 2, 28, half - 2, editor.query().isEmpty() && !searching
                    ? editor.text("search") : editor.query(), searching, () -> searching = true);
            List<ConfigOption> options = editor.matches();
            lines = Math.max(1, (h - 123) / 26);
            first = Math.max(0, Math.min(first, options.size() - 1));
            first -= first % lines;
            ConfigOption hovered = null;
            if (options.isEmpty()) center(editor.text("no_results"), w / 2, 64, 0xaaaaaa);
            for (int i = 0; i < lines && first + i < options.size(); i++) {
                int y = 54 + i * 26;
                ConfigOption option = options.get(first + i);
                row(left, y, width, option);
                if (mx >= left && mx < left + width / 2 && my >= y && my < y + 24) hovered = option;
            }
            int y = h - 68;
            button(left, y, 34, "<", first > 0, () -> first -= lines);
            button(left + width - 34, y, 34, ">", first + lines < options.size(), () -> first += lines);
            center((1 + first / lines) + " / " + Math.max(1, (options.size() + lines - 1) / lines),
                    w / 2, y + 6, 0xffffff);
            center(editor.status(), w / 2, h - 42, editor.statusColor());
            int third = (width - 8) / 3;
            button(left, h - 26, third, editor.resetLabel(), editor.canReset(), editor::reset);
            button(left + third + 4, h - 26, width - 2 * third - 8,
                    panel.get(editor.dirty() ? "gui.cancel" : "gui.done"), !editor.busy(), this::close);
            button(left + width - third, h - 26, third, editor.text("save"), editor.canSave(),
                    () -> editor.submit(request -> LegacyConfigChannel.send(server, false, request)));
            if (hovered != null) tooltip(hovered, w, h);
        } catch (Throwable error) {
            throw new IllegalStateException("Could not draw Keel settings", error);
        }
    }

    private void row(int x, int y, int width, ConfigOption key) throws Throwable {
        String value = editor.value(key);
        int input = x + width / 2;
        int space = width - width / 2 - 52;
        label(clip(editor.text(key.key), width / 2 - 5, false), x, y + 2,
                editor.invalid(key) ? 0xff5555 : editor.changed(key) ? 0xffff55 : 0xffffff);
        String detail = editor.detail(key);
        //? if netty40 {
        /*if (key == ConfigOption.BATCH) detail = editor.text("unsupported");
        *///?} else if launchwrapper {
        /*if (key == ConfigOption.BATCH) detail = "QUIC · " + editor.timing(key);
        *///?}
        label(clip(detail, width / 2 - 5, false), x, y + 13, 0xaaaaaa);
        List<String> choices = editor.choices(key);
        if (choices.isEmpty()) {
            input(input, y, space, value, editing == key, () -> { editing = key; selectAll = true; });
        } else {
            button(input, y, space, editor.show(key, value), !editor.busy(),
                    () -> editor.edit(key, choices.get((choices.indexOf(value) + 1) % choices.size())));
        }
        button(x + width - 48, y, 48, panel.get("controls.reset"), !editor.busy() && !value.equals(key.fallback),
                () -> editor.edit(key, key.fallback));
    }

    private void tooltip(ConfigOption key, int width, int height) throws Throwable {
        int w = Math.min(242, width - 18);
        List<String> text = new ArrayList<>();
        text.add(editor.text(key.key));
        String help = editor.text(key.key + ".help");
        while (panel.pixels(help) > w - 12) {
            int n = clip(help, w - 12, false).length() - 3;
            if (n <= 0) break;
            text.add(help.substring(0, n));
            help = help.substring(n);
        }
        text.add(help);
        text.add(editor.text("default", editor.show(key, key.fallback)));
        if (editor.pending(key)) text.add(editor.text("current", editor.show(key, editor.running(key))));
        text.add(key.key);
        int h = 9 + text.size() * 11;
        int x = Math.min(mouseX + 9, width - w - 6);
        int y = Math.min(mouseY + 9, height - h - 6);
        rect(x, y, w, h, 0xff39116b);
        rect(x + 1, y + 1, w - 2, h - 2, 0xff100017);
        for (int i = 0; i < text.size(); i++) {
            label(clip(text.get(i), w - 12, false), x + 6, y + 5 + i * 11,
                    i == 0 ? 0xffff55 : i == text.size() - 1 ? 0xaaaaaa : 0xffffff);
        }
    }
}
