package smoke;

import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.render.LitematicaRenderer;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.selection.AreaSelection;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.ClientSnapshot;
import fi.dy.masa.malilib.event.TickHandler;

public final class MeshSmoke implements ClientModInitializer
{
    private final boolean voidTest="voidTest".equals(System.getProperty("plus.mode"));
    private int voidTick;
    private BrowserSmoke browser;
    private int configTick;
    private boolean started;
    private AccuracySmoke accuracy;
    @Override public void onInitializeClient()
    {
        System.out.println("MESH_TEST starting");
        TickHandler.getInstance().registerClientTickHandler(this::tick);
    }

    private void tick(Minecraft mc)
    {
        if ("configTabs".equals(System.getProperty("plus.mode")) && started) {
            if (mc.gui.screen() instanceof fi.dy.masa.litematica.gui.GuiMainMenu menu) {
                if (++configTick==10) Screenshot.grab(mc.gameDirectory,"menu.png",mc.gameRenderer.mainRenderTarget(),1,msg->{});
                if (configTick==15) {
                    var event=new net.minecraft.client.input.MouseButtonEvent(260,40,new net.minecraft.client.input.MouseButtonInfo(0,0));
                    menu.mouseClicked(event,false);
                    if (!(mc.gui.screen() instanceof plus.PlusConfig.Screen)) throw new AssertionError("Missing Plus menu button");
                    configTick=0;
                }
                return;
            }
            if (!(mc.gui.screen() instanceof plus.PlusConfig.Screen screen)) return;
            ++configTick;
            if (configTick==10 || configTick==30 || configTick==50) {
                int expected=configTick==30 ? 11 : 5;
                if (screen.getConfigs().size()!=expected) throw new AssertionError("Wrong tab size");
                Screenshot.grab(mc.gameDirectory,"tab"+configTick+".png",mc.gameRenderer.mainRenderTarget(),1,msg->{});
            }
            if (configTick==15 || configTick==35) {
                var event=new net.minecraft.client.input.MouseButtonEvent(configTick==15?85:25,35,
                        new net.minecraft.client.input.MouseButtonInfo(0,0));
                screen.mouseClicked(event,false);
                screen.mouseReleased(event);
            }
            if (configTick==60) {
                System.out.println("CONFIG TABS PASS");
                mc.stop();
            }
            return;
        }
        if (!started && mc.gui.screen() != null && mc.gui.overlay() == null)
        {
            System.out.println("MESH_TEST opening test world " + mc.gui.screen().getClass());
            String backend = com.mojang.blaze3d.systems.RenderSystem.getDevice().getDeviceInfo().backendName();
            if (!backend.equalsIgnoreCase("OpenGL"))
                throw new AssertionError("Unexpected graphics backend " + backend);
            started = true;
            mc.options.pauseOnLostFocus = false;
            if (!voidTest) org.lwjgl.glfw.GLFW.glfwHideWindow(mc.getWindow().handle());
            if ("searchBench".equals(System.getProperty("plus.mode"))) {
                SearchSmoke.start(mc);
                return;
            }
            if ("configTabs".equals(System.getProperty("plus.mode"))) {
                fi.dy.masa.malilib.gui.GuiBase.openGui(new fi.dy.masa.litematica.gui.GuiMainMenu());
                return;
            }
            if (System.getProperty("plus.mode").equals("bench")) {
                try {
                    Class.forName("fi.dy.masa.litematica.gui.thumbnail.PreviewBenchmark").getMethod("start", Minecraft.class).invoke(null, mc);
                } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                return;
            }
            var settings = new LevelSettings(voidTest?"Void Preview":"Mesh test", GameType.CREATIVE,
                    LevelSettings.DifficultySettings.DEFAULT, true, WorldDataConfiguration.DEFAULT);
            mc.createWorldOpenFlows().createFreshLevel("mesh-test-" + System.nanoTime(), settings,
                    new WorldOptions(1L, false, false), provider -> {
                        var dims=provider.lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_PRESET).getOrThrow(WorldPresets.FLAT).value().createWorldDimensions();
                        if (!voidTest) return dims;
                        var flat=new net.minecraft.world.level.levelgen.flat.FlatLevelGeneratorSettings(java.util.Optional.empty(),
                            provider.lookupOrThrow(net.minecraft.core.registries.Registries.BIOME).getOrThrow(net.minecraft.world.level.biome.Biomes.THE_VOID),java.util.List.of());
                        flat.getLayersInfo().add(new net.minecraft.world.level.levelgen.flat.FlatLayerInfo(1,Blocks.AIR));
                        flat.updateLayers();
                        return dims.replaceOverworldGenerator(provider,new net.minecraft.world.level.levelgen.FlatLevelSource(flat));
                    }, mc.gui.screen());
            return;
        }
        if (mc.level == null || mc.player == null || !started) return;
        if (voidTest) {
            if (++voidTick==3) {
                var server=mc.getSingleplayerServer();
                var id=mc.player.getUUID();
                server.execute(()->{
                    var player=server.getPlayerList().getPlayer(id);
                    player.getAbilities().flying=true;
                    player.onUpdateAbilities();
                    player.teleportTo(0.5,64,0.5);
                });
            }
            if (voidTick==25) {
                mc.player.setYRot(0);
                mc.player.setXRot(0);
                var file=mc.gameDirectory.toPath().resolve("schematics/preview.litematic");
                System.out.println("VOID loading "+file);
                LitematicaSchematic.ClientRead.start(file,mc).thenAccept(s->{
                    fi.dy.masa.litematica.data.SchematicHolder.getInstance().addSchematic(s,true);
                    var m=DataManager.getSchematicPlacementManager();
                    var pl=SchematicPlacement.createFor(s,new BlockPos(-105,-50,36),file.getFileName().toString(),true,true);
                    m.addSchematicPlacement(pl,false);
                    m.setSelectedSchematicPlacement(pl);
                    System.out.println("VOID placed "+pl.getOrigin()+" player="+mc.player.position());
                }).exceptionally(e->{e.printStackTrace();return null;});
            }
            if (voidTick==180 || voidTick==400) Screenshot.grab(mc.gameDirectory,"void"+voidTick+".png",mc.gameRenderer.mainRenderTarget(),1,msg->{});
            return;
        }
        if (System.getProperty("plus.mode").startsWith("browser")) {
            if (browser == null) browser = new BrowserSmoke();
            browser.tick(mc);
            return;
        }
        if (accuracy == null) {
            boolean world = System.getProperty("plus.mode").equals("world");
            if (world != plus.Boot.WORLD || world != java.util.Arrays.stream(
                fi.dy.masa.litematica.world.WorldSchematic.class.getDeclaredMethods()).anyMatch(m -> m.getName().equals("projection")))
                throw new AssertionError("World switch");
            if (new plus.PlusConfig.Screen().getConfigs().size() != 5) throw new AssertionError("Missing options");
            if (plus.PlusConfig.Generic.PRINTER_ENABLED.getBooleanValue()) throw new AssertionError("Printer default");
            System.out.println("PLUS SETTINGS PASS");
            accuracy = new AccuracySmoke();
        }
        accuracy.tick(mc);
    }
}
