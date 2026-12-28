package smoke;

import java.nio.file.Path;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import org.lwjgl.glfw.GLFW;
import fi.dy.masa.malilib.util.StringUtils;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.gui.GuiSchematicLoad;
import fi.dy.masa.litematica.gui.thumbnail.ThumbnailRequest;
import fi.dy.masa.litematica.gui.widgets.WidgetSchematicBrowser;
import fi.dy.masa.litematica.gui.widgets.WidgetSchematicGrid;
import fi.dy.masa.malilib.gui.GuiBase;

/** Test real grid rendering, scrolling, view switching and disk reuse. */
final class BrowserSmoke extends GuiSchematicLoad
{
    private int tick;
    private int initialHash, rotatedHash, waitTicks, repeats;
    private MouseButtonEvent orbitButton;

    private int panel(String name) throws ReflectiveOperationException {
        var field = fi.dy.masa.litematica.gui.widgets.AsyncSchematicBrowser.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(getListWidget());
    }

    private int orbitHash() {
        var items = map(fi.dy.masa.litematica.gui.widgets.AsyncSchematicBrowser.class,"orbitImages");
        if (items.size()!=1) throw new AssertionError("Missing orbit image");
        var pair=(org.apache.commons.lang3.tuple.Pair<?,?>)items.values().iterator().next();
        var tex=(net.minecraft.client.renderer.texture.DynamicTexture)pair.getRight();
        if (tex.getPixels().getWidth()!=1080 || tex.getPixels().getHeight()!=1080)
            throw new AssertionError("Unexpected preview resolution");
        return tex.getPixels().getPixelBytes().clear().hashCode();
    }
    @SuppressWarnings("unchecked")
    private <T> Map<Path, T> map(Class<?> type, String name)
    {
        try
        {
            var field = type.getDeclaredField(name);
            field.setAccessible(true);
            return (Map<Path, T>) field.get(getListWidget());
        }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private void toggle()
    {
        String label = StringUtils.translate("litematica.gui.label.schematic_load.checkbox.thumbnails");
        var click = new MouseButtonEvent(getScreenWidth() - getStringWidth(label) - 23, 12,
                new MouseButtonInfo(0, 0));
        onMouseClicked(click, false);
        onMouseReleased(click);
    }

    private int samples() {
        try {
            var field=fi.dy.masa.litematica.gui.widgets.AsyncSchematicBrowser.class.getDeclaredField("orbit");
            field.setAccessible(true);
            var orbit=(fi.dy.masa.litematica.gui.thumbnail.OrbitPreview)field.get(getListWidget());
            return orbit==null?0:orbit.samples();
        } catch (ReflectiveOperationException e) {throw new AssertionError(e);}
    }

    void tick(Minecraft mc)
    {
        if (++tick == 35) {
            plus.PlusConfig.Generic.THUMBNAILS.setBooleanValue(true);
            plus.PlusConfig.Generic.ORBIT.setBooleanValue(true);
            GuiBase.openGui(this);
        }
        if (tick < 37) return;
        var browser = getListWidget();
        if (tick==101) plus.PlusConfig.Generic.ORBIT.setBooleanValue(false);
        if (tick==104 && (samples()!=0 || !map(fi.dy.masa.litematica.gui.widgets.AsyncSchematicBrowser.class,"orbitImages").isEmpty())) {
            if (++waitTicks>100) throw new AssertionError("Disabled preview still active");
            --tick;
            return;
        }
        if (tick==105) plus.PlusConfig.Generic.ORBIT.setBooleanValue(true);
        if (tick == 37 || tick == 38 || tick == 39 || tick == 105 || tick == 245) {
            var entries = browser.getCurrentEntries();
            if (entries.isEmpty() && ++waitTicks<400) { --tick; return; }
            var entry = entries.stream().filter(e -> e.getName().equals("mixed.litematic")).findFirst().orElseThrow();
            int index = tick == 38 || tick == 105 || tick == 245 ? Math.min(1, entries.size()-1) : entries.indexOf(entry);
            long start = System.nanoTime();
            browser.setLastSelectedEntry(entries.get(index), index);
            System.out.println("BROWSER select=" + entries.get(index).getName() + " us=" + (System.nanoTime()-start)/1000);
        }
        if (tick==70 || tick==74 || tick==80 || tick==84 || tick==90 || tick==100 || tick==310) {
            int expected=tick==74 || tick==310 && repeats==1?1:16;
            if(samples()!=expected) {
                if(++waitTicks>1800) throw new AssertionError("Expected "+expected+" spp, got "+samples());
                --tick;
                return;
            }
            waitTicks=0;
            System.out.println("BROWSER tick="+tick+" spp="+samples()+" hash="+orbitHash());
        }
        if (tick == 70) {

            initialHash=orbitHash();
            try {
                orbitButton=new MouseButtonEvent(panel("panelX")+16,panel("panelY")+12,new MouseButtonInfo(0,0));
            } catch (ReflectiveOperationException ex) {throw new AssertionError(ex);}
            if (!onMouseClicked(orbitButton,false) || !onMouseDragged(orbitButton,100,-65))
                throw new AssertionError("Drag not consumed");
        }
        if (tick==74) {
            onMouseDragged(orbitButton,140,65);
            onMouseReleased(orbitButton);
        }
        if (tick==80) {
            if (initialHash!=orbitHash()) throw new AssertionError("360 degree rotation mismatch");
            onMouseClicked(orbitButton,false);
            onMouseDragged(orbitButton,100,-65);
            onMouseReleased(orbitButton);
        }
        if (tick == 84) {
            if (initialHash==orbitHash()) throw new AssertionError("No camera change");
            rotatedHash=orbitHash();
            try {
                if (!onMouseScrolled(panel("panelX")+panel("panelHeight")/2,panel("panelY")+panel("panelHeight")/2,0,4))
                    throw new AssertionError("Zoom not consumed");
            } catch (ReflectiveOperationException e) {throw new AssertionError(e);}
        }
        if (tick == 90) {
            if (rotatedHash==orbitHash()) throw new AssertionError("No zoom change");
            Screenshot.grab(mc.gameDirectory,"rotated.png",mc.gameRenderer.mainRenderTarget(),1,msg->{});
            onMouseClicked(new MouseButtonEvent(orbitButton.x(),orbitButton.y(),new MouseButtonInfo(1,0)),false);
        }
        if (tick==100 && initialHash!=orbitHash()) throw new AssertionError("Reset did not restore preview");
        if (tick == 125) plus.PlusConfig.Generic.COLUMNS.setIntegerValue(5);
        if (tick == 160) plus.PlusConfig.Generic.COLUMNS.setIntegerValue(2);
        if (tick == 190) plus.PlusConfig.Generic.COLUMNS.setIntegerValue(0);
        if (tick == 145 || tick == 180) {
            try {
                var field = WidgetSchematicGrid.class.getDeclaredField("columns");
                field.setAccessible(true);
                if (field.getInt(browser) != (tick == 145 ? 5 : 2)) throw new AssertionError("Column count");
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }
        if (tick == 145 || tick == 180 || tick == 195 || tick == 225 || tick == 290) Screenshot.grab(mc.gameDirectory, "grid" + tick + ".png", mc.gameRenderer.mainRenderTarget(), 1, msg -> {});
        if (tick == 100 || tick == 300) {
            var images = map(WidgetSchematicGrid.class, "thumbnails");
            System.out.println("BROWSER images=" + images.keySet());
            System.out.println("BROWSER selected=" + browser.getLastSelectedEntry());
            if (images.keySet().stream().noneMatch(p -> p.endsWith("mixed.litematic"))) throw new AssertionError("Missing Java thumbnail");
            if (tick == 100 && !map(WidgetSchematicBrowser.class, "cachedPreviewImages").isEmpty()) throw new AssertionError("Left image leaked into details");
            try {
                var field = fi.dy.masa.litematica.gui.widgets.AsyncSchematicBrowser.class.getDeclaredField("result");
                field.setAccessible(true);
                var info = (org.apache.commons.lang3.tuple.Pair<?,?>)field.get(browser);
                if (info == null) throw new AssertionError("Missing metadata");
                String name = ((fi.dy.masa.litematica.schematic.SchematicMetadata) info.getRight()).getName();
                if (tick == 100 && !name.contains("192")) throw new AssertionError("Out-of-order metadata");
                System.out.println("BROWSER right panel=" + name);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            Screenshot.grab(mc.gameDirectory, "grid" + tick + ".png", mc.gameRenderer.mainRenderTarget(), 1, msg -> {});
        }
        if (tick == 200 || tick == 230) toggle();
        if (tick == 220 && browser instanceof WidgetSchematicGrid) throw new AssertionError("List toggle");
        if (tick == 310) {
            if (map(fi.dy.masa.litematica.gui.widgets.AsyncSchematicBrowser.class,"orbitImages").isEmpty()) {
                if (++waitTicks>400) throw new AssertionError("Preview timeout");
                --tick;
                return;
            }
            if ("browserGpuRepeat".equals(System.getProperty("plus.mode")) && repeats++<7) {
                if (repeats==1) {
                    onMouseClicked(orbitButton,false);
                    onMouseDragged(orbitButton,5,-2);
                    tick=309;
                    return;
                }
                onMouseReleased(orbitButton);
                onMouseClicked(new MouseButtonEvent(orbitButton.x(),orbitButton.y(),new MouseButtonInfo(1,0)),false);
                tick=309;
                return;
            }
            Screenshot.grab(mc.gameDirectory,"orbit.png",mc.gameRenderer.mainRenderTarget(),1,msg->{});
        }
        if ("browserSearch".equals(System.getProperty("plus.mode"))) {
            if (tick==320 || tick==365) {
                for (int ch:"MiXeD".toCharArray())
                    browser.onCharTyped(new net.minecraft.client.input.CharacterEvent(ch));
            }
            if (tick==328 || tick==373) {
                var found=browser.getCurrentEntries();
                if (found.size()!=1 || !found.getFirst().getName().equals("mixed.litematic"))
                    throw new AssertionError("Search failed "+found);
                browser.onKeyTyped(new net.minecraft.client.input.KeyEvent(259,0,0));
                for (int ch:"|BLUE".toCharArray())
                    browser.onCharTyped(new net.minecraft.client.input.CharacterEvent(ch));
            }
            if (tick==340 || tick==385) {
                if (browser.getCurrentEntries().size()!=2) throw new AssertionError("OR/Backspace failed");
                browser.onKeyTyped(new net.minecraft.client.input.KeyEvent(256,0,0));
            }
            if (tick==350) toggle();
            if (tick==395) browser.switchToDirectory(browser.getCurrentDirectory().resolve("sub"));
            if (tick==405) {
                if (browser.getCurrentEntries().size()!=1) throw new AssertionError("Switch directory");
                browser.switchToParentDirectory();
            }
            if (tick==418) {
                if (browser.getCurrentEntries().size()!=4) throw new AssertionError("Parent directory");
                System.out.println("SEARCH GUI PASS");
            }
        }
        if (tick == ("browserSearch".equals(System.getProperty("plus.mode"))?420:320)) {
            System.out.println("BROWSER PASS");
            mc.stop();
        }
    }
}
