package plus;

import java.util.List;
import com.google.gson.JsonObject;
import net.fabricmc.api.ModInitializer;
import fi.dy.masa.malilib.config.*;
import fi.dy.masa.malilib.config.options.*;
import fi.dy.masa.malilib.event.*;
import fi.dy.masa.malilib.hotkeys.*;
import fi.dy.masa.malilib.registry.Registry;
import fi.dy.masa.malilib.util.data.ModInfo;
import fi.dy.masa.malilib.util.data.json.JsonUtils;
import fi.dy.masa.malilib.gui.GuiConfigsBase;

public final class PlusConfig implements ModInitializer, IConfigHandler, IKeybindProvider {
    public static final String NAME = "Litematica Plus";
    static final String ID = "litematica_plus";
    public static final class Generic {
        private static final String GENERIC_KEY = ID + ".config.generic";
        public static final ConfigBoolean THUMBNAILS = new ConfigBoolean("thumbnails", true).apply(GENERIC_KEY);
        public static final ConfigBoolean CUSTOM_GZIP = new ConfigBoolean("customPreviewGzip", false).apply(GENERIC_KEY);
        public static final ConfigBoolean ORBIT = new ConfigBoolean("orbitPreview", true).apply(GENERIC_KEY);
        public static final ConfigInteger COLUMNS = new ConfigInteger("thumbnailColumns", 0, 0, 32).apply(GENERIC_KEY);
        public static final ConfigBoolean WORLD = new ConfigBoolean("replaceWorld", true).apply(GENERIC_KEY);
        public static final ConfigBoolean       PRINTER_ENABLED             = new ConfigBoolean("printerEnabled", false).apply(GENERIC_KEY);
        public static final ConfigBoolean       PRINTER_SELECTED_ONLY       = new ConfigBoolean("printerSelectedOnly", true).apply(GENERIC_KEY);
        public static final ConfigBoolean       PRINTER_AIR_PLACE           = new ConfigBoolean("printerAirPlace", false).apply(GENERIC_KEY);
        public static final ConfigInteger       PRINTER_RANGE               = new ConfigInteger("printerRange", 0, 0, Integer.MAX_VALUE).apply(GENERIC_KEY);
        public static final ConfigBoolean       PRINTER_SHULKER             = new ConfigBoolean("printerShulker", false).apply(GENERIC_KEY);
        public static final ConfigBoolean       PRINTER_UNLIMITED           = new ConfigBoolean("printerUnlimited", true).apply(GENERIC_KEY);
        public static final ConfigInteger       PRINTER_PER_TICK            = new ConfigInteger("printerPerTick", 5, 1, 65565).apply(GENERIC_KEY);
        public static final ConfigBoolean       PRINTER_WAIT_FOR_ACK        = new ConfigBoolean("printerWaitForAck", true).apply(GENERIC_KEY);
        public static final ConfigInteger       PRINTER_COOLDOWN_TICKS      = new ConfigInteger("printerCooldownTicks", 4, 0, 200).apply(GENERIC_KEY);
        public static final ConfigInteger       PRINTER_MAX_PENDING         = new ConfigInteger("printerMaxPending", 64, 1, 256).apply(GENERIC_KEY);
        static final ConfigHotkey TOGGLE = new ConfigHotkey("printerToggle", "").apply(GENERIC_KEY);
        static final List<IConfigBase> GENERAL = List.of(WORLD, THUMBNAILS, COLUMNS, ORBIT, CUSTOM_GZIP);
        static final List<IConfigBase> PRINTER = List.of(PRINTER_ENABLED, TOGGLE, PRINTER_SELECTED_ONLY,
                PRINTER_RANGE, PRINTER_AIR_PLACE, PRINTER_SHULKER, PRINTER_UNLIMITED, PRINTER_PER_TICK,
                PRINTER_WAIT_FOR_ACK, PRINTER_COOLDOWN_TICKS, PRINTER_MAX_PENDING);
        static final List<IConfigBase> OPTIONS = java.util.stream.Stream.concat(GENERAL.stream(), PRINTER.stream()).toList();
    }
    public void onInitialize() {
        InitializationHandler.getInstance().registerInitializationHandler(() -> {
            ConfigManager.getInstance().registerConfigHandler(ID, this);
            InputEventHandler.getKeybindManager().registerKeybindProvider(this);
            Generic.TOGGLE.getKeybind().setCallback(new KeyCallbackToggleBooleanConfigWithMessage(Generic.PRINTER_ENABLED));
            Registry.CONFIG_SCREEN.registerConfigScreenFactory(new ModInfo(ID, NAME, Screen::new));
        });
    }
    public void addKeysToMap(IKeybindManager manager) { manager.addKeybindToMap(Generic.TOGGLE.getKeybind()); }
    public void addHotkeys(IKeybindManager manager) {
        manager.addHotkeysForCategory(NAME, "litematica_plus.title", List.of(Generic.TOGGLE));
    }
    public void load() {
        if (!java.nio.file.Files.exists(Boot.FILE)) return;
        var data = JsonUtils.parseJsonFile(Boot.FILE);
        if (data != null && data.isJsonObject()) ConfigUtils.readConfigBase(data.getAsJsonObject(), "Plus", Generic.OPTIONS);
    }
    public void save() {
        var data = new JsonObject();
        ConfigUtils.writeConfigBase(data, "Plus", Generic.OPTIONS);
        JsonUtils.writeJsonToFile(data, Boot.FILE);
    }
    public static final class Screen extends GuiConfigsBase {
        private boolean printer;

        public Screen() { super(10, 50, ID, null, "litematica_plus.title"); }

        @Override public void initGui() {
            super.initGui();
            clearOptions();
            int x = addTab(10, "litematica_plus.tab.general", false);
            addTab(x, "litematica_plus.tab.printer", true);
        }

        private int addTab(int x, String key, boolean showPrinter) {
            String label = fi.dy.masa.malilib.util.StringUtils.translate(key);
            int width = Math.max(60, getStringWidth(label) + 16);
            var tab = new fi.dy.masa.malilib.gui.button.ButtonGeneric(x, 26, width, 20, label);
            tab.setEnabled(printer != showPrinter);
            addButton(tab, (button, mouse) -> {
                printer = showPrinter;
                reCreateListWidget();
                getListWidget().resetScrollbarPosition();
                initGui();
            });
            return x + width + 2;
        }

        @Override public List<ConfigOptionWrapper> getConfigs() {
            return ConfigOptionWrapper.createFor(printer ? Generic.PRINTER : Generic.GENERAL);
        }
    }
}
