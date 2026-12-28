package fi.dy.masa.litematica.gui.widgets;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.tuple.Pair;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.gui.GuiSchematicLoad;
import fi.dy.masa.litematica.gui.thumbnail.ThumbnailRequest;
import fi.dy.masa.litematica.schematic.SchematicMetadata;
import fi.dy.masa.litematica.schematic.SchematicSchema;
import fi.dy.masa.malilib.render.GuiContext;
import plus.MetadataCache;
import fi.dy.masa.litematica.gui.thumbnail.OrbitPreview;
import fi.dy.masa.malilib.render.RenderUtils;
import fi.dy.masa.malilib.util.StringUtils;
import net.minecraft.client.renderer.RenderPipelines;
import plus.PlusConfig;

public class AsyncSchematicBrowser extends WidgetSchematicBrowser
{
    private plus.SchematicIndex index;
    private plus.SchematicIndex.Result displayed;
    private DirectoryEntry restore;
    private String query="";

    public void takeIndex(AsyncSchematicBrowser old) {
        if (old.index!=null && old.index.root.equals(currentDirectory)) {
            stopIndex();
            index=old.index;
            old.index=null;
        }
        restore=old.getLastSelectedEntry();
    }

    private void stopIndex() {
        if (index!=null) index.close();
        index=null;
        displayed=null;
    }

    @Override public void removed() {
        stopIndex();
        super.removed();
    }

    @Override protected void refreshBrowserEntries() {
        if (currentDirectory==null) return;
        if (index==null || !currentDirectory.equals(index.root)) {
            stopIndex();
            restore=null;
            listContents.clear();
            resetScrollbarPosition();
            reCreateListEntryWidgets();
            index=new plus.SchematicIndex(currentDirectory,getFileFilter());
        }
        String text=getFilterText();
        if (!text.equals(query)) {
            query=text;
            restore=null;
            resetScrollbarPosition();
        }
        index.search(text);
        applySearch();
    }

    protected final void applySearch() {
        var next=index==null?null:index.current();
        if (next==null || next==displayed) return;
        boolean queryChanged=displayed!=null && !displayed.query().equals(next.query());
        if (queryChanged) {
            clearSelection();
            resetScrollbarPosition();
        }
        var selected=restore!=null?restore:getLastSelectedEntry();
        boolean reveal=restore!=null;
        restore=null;
        displayed=next;
        listContents.clear();
        listContents.addAll(next.entries());
        int pos=selected==null?-1:listContents.indexOf(selected);
        if (selected!=null) {
            if (pos<0) clearSelection();
            else {
                if (listContents.get(pos)!=selected) resetSelection();
                setLastSelectedEntry(listContents.get(pos),pos);
            }
        }
        reCreateListEntryWidgets();
        if (reveal && pos>=0) {
            if (this instanceof WidgetSchematicGrid grid) grid.showEntry(pos);
            else getScrollbar().setValue(pos);
        }
    }

    @Override public void drawContents(GuiContext ctx,int mouseX,int mouseY,float partialTicks) {
        applySearch();
        super.drawContents(ctx,mouseX,mouseY,partialTicks);
    }

    private OrbitPreview orbit;
    private final Map<Path,Pair<Identifier,DynamicTexture>> orbitImages = new java.util.HashMap<>();
    private int panelX, panelY, panelHeight, textEnd;
    private boolean measuring, dragging;

    private Path current;
    private CompletableFuture<MetadataCache.Selection> pending;
    private Pair<SchematicSchema, SchematicMetadata> result;

    public AsyncSchematicBrowser(int x, int y, GuiSchematicLoad parent)
    {
        super(x, y, 100, 100, parent, parent);
    }

    private void resetSelection()
    {
        clearOrbit();
        if (pending != null) pending.cancel(false);
        pending = null;
        current = null;
        result = null;
        for (var entry : cachedPreviewImages.values()) mc.getTextureManager().release(entry.getLeft());
        cachedPreviewImages.clear();
    }

    @Override public void onClose()
    {
        stopIndex();
        resetSelection();
        super.onClose();
    }

    @Override public void clearSchematicMetadataCache()
    {
        resetSelection();
        super.clearSchematicMetadataCache();
    }

    @Override protected void drawAdditionalContents(GuiContext ctx, int mouseX, int mouseY)
    {
        var entry = getLastSelectedEntry();
        if (current != null && (entry == null || !current.equals(entry.getFullPath()))) resetSelection();
        if (current != null && (orbit != null) != interactive()) resetSelection();
        textEnd = posY;
        measuring = true;
        try { super.drawAdditionalContents(ctx, mouseX, mouseY); }
        finally { measuring = false; }
        if (!interactive() || result == null || textEnd == posY) return;
        int available = infoWidth - 8;
        panelY = textEnd + 4;
        panelHeight = Math.min(available, posY + Math.min(infoHeight, parent.getMaxInfoHeight()) - 4 - panelY);
        panelX = posX + totalWidth - infoWidth + 4 + (available-panelHeight)/2;
        if (panelHeight < 20) return;
        if (orbit == null) orbit = new OrbitPreview(current);
        int width = panelHeight;
        var pixels = orbit.poll(width-4,panelHeight-4);
        if (pixels != null) {
            var previous = orbitImages.get(current);
            if (previous != null && previous.getRight().getPixels().getWidth() == pixels.side()) {
                var texture = previous.getRight();
                texture.getPixels().getPixelBytes().clear().put(pixels.rgba());
                texture.upload();
            } else {
                if (previous != null) mc.getTextureManager().release(orbitImages.remove(current).getLeft());
                upload(current,pixels,orbitImages,"orbit/");
            }
        }
        boolean hover = inside(mouseX,mouseY);
        RenderUtils.drawOutlinedBox(ctx,panelX,panelY,width,panelHeight,0x90202A36,
                hover || dragging ? 0xFF96CEEF : 0xFF526171);
        var image = orbitImages.get(current);
        if (image != null) {
            ctx.blit(RenderPipelines.GUI_TEXTURED,image.getLeft(),panelX+2,panelY+2,
                    0f,0f,width-4,panelHeight-4,width-4,panelHeight-4);
            if (hover && !dragging)
                RenderUtils.drawHoverText(ctx,mouseX,mouseY,java.util.List.of(StringUtils.translate("litematica_plus.orbit.hint")));
        } else {
            String message = StringUtils.translate(orbit.failed() ? "litematica_plus.orbit.empty" : "litematica_plus.orbit.loading");
            drawString(ctx,message,panelX+(width-mc.font.width(message))/2,panelY+panelHeight/2-4,0xFFCED8E4);
        }
    }

    @Override public void drawString(GuiContext ctx, String str, int x, int y, int color) {
        if (measuring) textEnd = Math.max(textEnd,y+10);
        super.drawString(ctx,str,x,y,color);
    }

    private boolean interactive() {
        return current != null && PlusConfig.Generic.ORBIT.getBooleanValue()
                && current.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".litematic");
    }

    private void clearOrbit() {
        if (orbit != null) orbit.close();
        orbit = null;
        dragging = false;
        panelHeight = 0;
        for (var image : orbitImages.values()) mc.getTextureManager().release(image.getLeft());
        orbitImages.clear();
    }

    private boolean inside(double x,double y) {
        return orbit != null && panelHeight>=20 && x>=panelX && x<panelX+panelHeight && y>=panelY && y<panelY+panelHeight;
    }

    public boolean orbitScroll(double x,double y,double delta) {
        if (!inside(x,y) || delta==0) return false;
        double u=(x-panelX-2)/(panelHeight-4)-.5;
        double v=(y-panelY-2)/(panelHeight-4)-.5;
        orbit.zoom(delta,Math.clamp(u,-.5,.5),Math.clamp(v,-.5,.5));
        return true;
    }

    public boolean orbitClick(double x,double y,int button) {
        if (!inside(x,y)) return false;
        if (button==1) orbit.reset();
        dragging = button==0;
        return button==0 || button==1;
    }

    public boolean orbitDrag(double dx,double dy) {
        if (!dragging) return false;
        orbit.drag(dx,dy);
        return true;
    }

    public boolean orbitRelease() {
        if (!dragging) return false;
        dragging=false;
        orbit.release();
        return true;
    }

    @Override protected Pair<SchematicSchema, SchematicMetadata> getSchematicVersionAndMetadata(DirectoryEntry entry)
    {
        Path file = entry.getFullPath();
        if (!file.equals(current))
        {
            resetSelection();
            current = file;
            pending = MetadataCache.request(file);
            if (interactive()) orbit = new OrbitPreview(file);
        }
        // Poll only the current selection. A late result cannot overwrite a new selection.
        if (pending != null && pending.isDone())
        {
            var selection = pending.getNow(null);
            pending = null;
            if (selection != null)
            {
                result = selection.info();
                if (!interactive() && selection.preview() != null) upload(file, selection.preview(), cachedPreviewImages, "preview/");
            }
        }
        return result;
    }

    protected void upload(Path file, ThumbnailRequest.Pixels pixels, Map<Path, Pair<Identifier, DynamicTexture>> images, String prefix)
    {
        NativeImage image = null;
        DynamicTexture texture = null;
        try
        {
            image = new NativeImage(pixels.side(), pixels.side(), false);
            image.getPixelBytes().put(pixels.rgba());

            Identifier id = Identifier.fromNamespaceAndPath("litematica_plus", prefix + DigestUtils.sha1Hex(file.toAbsolutePath().toString()));
            texture = new DynamicTexture(id::toString, image);
            this.mc.getTextureManager().register(id, texture);
            images.put(file, Pair.of(id, texture));
        }
        catch (Exception e)
        {
            if (texture != null) texture.close();
            else if (image != null) image.close();
            Litematica.LOGGER.warn("Failed to upload preview for {}", file, e);
        }
    }

}
