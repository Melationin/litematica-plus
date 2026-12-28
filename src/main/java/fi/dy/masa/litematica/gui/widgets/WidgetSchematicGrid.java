package fi.dy.masa.litematica.gui.widgets;

import java.nio.file.Path;
import fi.dy.masa.litematica.gui.thumbnail.PreviewAtlas;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import org.apache.commons.lang3.tuple.Pair;


import net.minecraft.client.renderer.RenderPipelines;
import org.lwjgl.glfw.GLFW;

import fi.dy.masa.litematica.gui.GuiSchematicLoad;
import fi.dy.masa.litematica.gui.Icons;
import fi.dy.masa.litematica.gui.thumbnail.ThumbnailRequest;
import fi.dy.masa.litematica.util.FileType;
import fi.dy.masa.malilib.gui.interfaces.IGuiIcon;
import fi.dy.masa.malilib.gui.widgets.WidgetDirectoryEntry;
import fi.dy.masa.malilib.render.GuiContext;
import fi.dy.masa.malilib.render.RenderUtils;
import fi.dy.masa.malilib.util.StringUtils;

/** The scrollbar addresses rows. File selection and the load actions still use flat entry indices. */
public final class WidgetSchematicGrid extends AsyncSchematicBrowser
{
    // Only inactive entries count against the budget. The render thread owns all textures.
    private record Saved(Pair<Identifier, DynamicTexture> texture, ThumbnailRequest.Stamp stamp,
                         long bytes) {}
    private static final LinkedHashMap<Path, Saved> IDLE = new LinkedHashMap<>();
    private static final long MAX_IDLE_BYTES = 16L << 20;
    private static long idleBytes;
    private final PreviewAtlas atlas = PreviewAtlas.get();
    private final Map<Path, DirectoryEntry> activeEntries = new HashMap<>();
    private final Map<Path, ThumbnailRequest> requests = new LinkedHashMap<>();

    public static void clearIdlePreviews()
    {
        var textures = Minecraft.getInstance().getTextureManager();
        for (Saved saved : IDLE.values()) textures.release(saved.texture().getLeft());
        IDLE.clear();
        idleBytes = 0;
    }

    private ThumbnailRequest acquire(Path path)
    {
        Saved saved = IDLE.remove(path);
        if (saved != null)
        {
            idleBytes -= saved.bytes();
            var texture = saved.texture();
            if (texture.getRight().getPixels() != null &&
                    mc.getTextureManager().getTexture(texture.getLeft()) == texture.getRight())
            {
                thumbnails.put(path, texture);
                return new ThumbnailRequest(path, saved.stamp(), atlas);
            }
        }
        return new ThumbnailRequest(path, null, atlas);
    }

    private void park(Path path, ThumbnailRequest job)
    {
        job.close();
        var texture = thumbnails.remove(path);
        if (texture == null) return;
        var pixels = texture.getRight().getPixels();
        if (job.state() == ThumbnailRequest.State.LOADING || job.state() == ThumbnailRequest.State.UNAVAILABLE ||
                job.takeInvalidation() || pixels == null)
        {
            mc.getTextureManager().release(texture.getLeft());
            return;
        }
        long bytes = 4L * pixels.getWidth() * pixels.getHeight();
        Saved old = IDLE.put(path, new Saved(texture, job.stamp(), bytes));
        idleBytes += bytes - (old == null ? 0 : old.bytes());
        while (idleBytes > MAX_IDLE_BYTES)
        {
            Saved evicted = IDLE.pollFirstEntry().getValue();
            idleBytes -= evicted.bytes();
            mc.getTextureManager().release(evicted.texture().getLeft());
        }
    }

    private static final int CELL_WIDTH = 68, CELL_HEIGHT = 68, MAX_CELL_HEIGHT = 84;
    private int columns = 1, rows = 1;
    private int requestedColumns;
    private float contentScale = 1;

    public WidgetSchematicGrid(int x, int y, GuiSchematicLoad parent)
    {
        super(x, y, parent);
    }

    private final Map<Path, Pair<Identifier, DynamicTexture>> thumbnails = new HashMap<>();

    private int availableHeight() { return Math.max(1, browserHeight - browserEntriesOffsetY - 8); }

    @Override protected void reCreateListEntryWidgets()
    {
        listWidgets.clear();
        int available = availableHeight();
        // Keep glyphs on whole physical pixels even at large automatic GUI scales.
        int guiScale = Math.max(1, mc.getWindow().getGuiScale());
        int gridScale = guiScale <= 2 ? guiScale : Math.ceilDiv(guiScale, 2);
        contentScale = (float) gridScale / guiScale;
        columns = Math.max(1, browserEntryWidth / Math.round(CELL_WIDTH * contentScale));
        requestedColumns = plus.PlusConfig.Generic.COLUMNS.getIntegerValue();
        if (requestedColumns > 0)
        {
            int minWidth = Math.max(16, Math.ceilDiv(48, guiScale));
            columns = Math.clamp(requestedColumns, 1, Math.max(1, browserEntryWidth / minWidth));
            contentScale = Math.min(1.5f, Math.min((float)browserEntryWidth / columns, available) / CELL_WIDTH);
            contentScale = Math.max(0.2f, contentScale);
        }
        rows = Math.max(1, available / Math.round(CELL_HEIGHT * contentScale));
        maxVisibleBrowserEntries = rows * columns;
        int totalRows = Math.ceilDiv(listContents.size(), columns);
        scrollBar.setMaxValue(Math.max(0, totalRows - rows));
        scrollBar.setValue(Math.min(scrollBar.getValue(), scrollBar.getMaxValue()));
        lastScrollbarPosition = scrollBar.getValue();
        int start = lastScrollbarPosition * columns;
        int end = Math.min(listContents.size(), start + maxVisibleBrowserEntries);
        int height = Math.min(Math.round(MAX_CELL_HEIGHT * contentScale), available / rows);
        var old = new HashMap<>(requests);
        for (int i = start; i < end; i++)
        {
            var entry = listContents.get(i);
            Path file = entry.getFullPath();
            old.remove(file);
            if (atlas != null && entry.type() == DirectoryEntryType.FILE && switch (FileType.fromName(entry.getName()))
            {
                case LITEMATICA_SCHEMATIC, SPONGE_SCHEMATIC, VANILLA_STRUCTURE -> true;
                default -> false;
            })
            {
                DirectoryEntry previous = activeEntries.put(file, entry);
                if (previous != null && previous != entry) park(file, requests.remove(file));
                requests.computeIfAbsent(file, this::acquire);
            }

            int col = (i - start) % columns;
            int left = col * browserEntryWidth / columns;
            int right = (col + 1) * browserEntryWidth / columns;
            int top = browserEntriesStartY + browserEntriesOffsetY + (i - start) / columns * height;
            listWidgets.add(new Cell(browserEntriesStartX + left, top, right - left - 2, height - 2, entry, i));
        }
        for (var file : old.keySet()) {
            activeEntries.remove(file);
            park(file, requests.remove(file));
        }
    }

    @Override public void onClose()
    {
        clearSchematicMetadataCache();
        super.onClose();
    }

    @Override public void clearSchematicMetadataCache()
    {
        requests.forEach(this::park);
        requests.clear();
        activeEntries.clear();
        super.clearSchematicMetadataCache();
        lastScrollbarPosition = -1;
    }

    public void showEntry(int index)
    {
        int row = index / columns;
        if (row < scrollBar.getValue()) scrollBar.setValue(row);
        else if (row >= scrollBar.getValue() + rows) scrollBar.setValue(row - rows + 1);
    }

    @Override public boolean onKeyTyped(KeyEvent input)
    {
        if (widgetSearchBar != null && widgetSearchBar.isSearchOpen() && onKeyTypedSearchBar(input)) return true;
        int last = listContents.size() - 1;
        if (last < 0) return super.onKeyTyped(input);
        int offset = switch (input.key())
        {
            case GLFW.GLFW_KEY_LEFT -> -1;
            case GLFW.GLFW_KEY_RIGHT -> 1;
            case GLFW.GLFW_KEY_UP -> -columns;
            case GLFW.GLFW_KEY_DOWN -> columns;
            case GLFW.GLFW_KEY_PAGE_UP -> -maxVisibleBrowserEntries;
            case GLFW.GLFW_KEY_PAGE_DOWN -> maxVisibleBrowserEntries;
            case GLFW.GLFW_KEY_HOME -> -listContents.size();
            case GLFW.GLFW_KEY_END -> listContents.size();
            default -> 0;
        };
        if (offset == 0) return super.onKeyTyped(input);
        int index = lastSelectedEntryIndex + offset;
        if (lastSelectedEntryIndex < 0 && Math.abs(offset) < listContents.size())
            index = scrollBar.getValue() * columns;
        index = Math.clamp(index, 0, last);
        setLastSelectedEntry(listContents.get(index), index);
        showEntry(index);
        return true;
    }

    @Override public boolean onMouseScrolled(double x, double y, double horizontal, double vertical)
    {
        if (vertical == 0 || x < posX || x >= posX + browserWidth || y < posY || y >= posY + browserHeight)
            return false;
        scrollBar.offsetValue(vertical > 0 ? -1 : 1);
        return true;
    }

    @Override public void drawContents(GuiContext ctx, int mouseX, int mouseY, float partialTicks)
    {
        applySearch();
        if (requestedColumns != plus.PlusConfig.Generic.COLUMNS.getIntegerValue())
        {
            reCreateListEntryWidgets();
            int selected = listContents.indexOf(getLastSelectedEntry());
            if (selected >= 0) showEntry(selected);
        }
        RenderUtils.drawOutlinedBox(ctx, posX, posY, browserWidth, browserHeight, 0xB0000000, COLOR_HORIZONTAL_BAR);
        int height = availableHeight();
        int total = Math.max(rows, Math.ceilDiv(listContents.size(), columns));
        scrollBar.render(ctx, mouseX, mouseY, partialTicks, posX + browserWidth - 9,
                browserEntriesStartY + browserEntriesOffsetY, 8, height, total * height / rows);
        if (scrollBar.getValue() != lastScrollbarPosition) reCreateListEntryWidgets();

        // Already resident images are bound before the first draw. Budget only new uploads.
        long deadline = 0;
        for (var job : requests.values())
        {
            if (job.takeInvalidation())
            {
                var stale = thumbnails.remove(job.file);
                if (stale != null) mc.getTextureManager().release(stale.getLeft());
            }
            if (deadline != 0 && System.nanoTime() >= deadline) continue;
            var pixels = job.takePixels();
            if (pixels == null) continue;
            if (deadline == 0) deadline = System.nanoTime() + 1_500_000;
            upload(job.file, pixels, thumbnails, "grid/");
        }
        drawAdditionalContents(ctx, mouseX, mouseY);
        hoveredWidget = null;
        for (var widget : listWidgets)
        {
            widget.render(ctx, mouseX, mouseY, widget.getEntry().equals(getLastSelectedEntry()));
            if (widget.isMouseOver(mouseX, mouseY)) hoveredWidget = widget;
        }
        if (widgetSearchBar != null)
        {
            widgetSearchBar.render(ctx, mouseX, mouseY, false);
            if (widgetSearchBar.isMouseOver(mouseX, mouseY)) hoveredWidget = widgetSearchBar;
        }
    }

    public static Icons iconForType(FileType fileType)
    {
        return switch (fileType)
        {
            case LITEMATICA_SCHEMATIC -> Icons.FILE_ICON_LITEMATIC;
            case SCHEMATICA_SCHEMATIC -> Icons.FILE_ICON_SCHEMATIC;
            case VANILLA_STRUCTURE -> Icons.FILE_ICON_VANILLA;
            case SPONGE_SCHEMATIC -> Icons.FILE_ICON_SPONGE_SCH;
            case JSON -> Icons.FILE_ICON_JSON;
            case TEXT -> Icons.FILE_ICON_TEXT;
            default -> Icons.DUMMY;
        };
    }

    private final class Cell extends WidgetDirectoryEntry
    {
        private final Path file;
        private final IGuiIcon icon;
        private final List<String> lines = new ArrayList<>(2);

        Cell(int x, int y, int width, int height, DirectoryEntry entry, int index)
        {
            super(x, y, width, height, false, entry, index, WidgetSchematicGrid.this, WidgetSchematicGrid.this.iconProvider);
            file = entry.getFullPath();
            icon = entry.type() == DirectoryEntryType.DIRECTORY ? iconProvider.getIconDirectory()
                    : iconForType(FileType.fromName(entry.getName()));
            wrapName(getDisplayName(), (int) (width / contentScale) - 6);
        }

        private void wrapName(String text, int limit)
        {
            String first = mc.font.plainSubstrByWidth(text, limit);
            if (first.length() == text.length())
            {
                lines.add(first);
                return;
            }
            // Prefer separators and avoid leaving just one letter on the second line.
            int split = first.length();
            int total = getStringWidth(text);
            if (total <= limit * 2)
            {
                int best = Integer.MAX_VALUE;
                for (int i = 1; i <= first.length(); ++i)
                {
                    if (Character.isLowSurrogate(text.charAt(i))) continue;
                    int right = getStringWidth(text.substring(i));
                    if (right > limit) continue;
                    int score = Math.abs(total - 2 * right);
                    if (" -_·".indexOf(text.charAt(i - 1)) >= 0) score -= limit / 2;
                    if (score < best)
                    {
                        best = score;
                        split = i;
                    }
                }
            }
            lines.add(text.substring(0, split).stripTrailing());
            String rest = text.substring(split).stripLeading();
            lines.add(getStringWidth(rest) <= limit ? rest : mc.font.plainSubstrByWidth(rest, limit - getStringWidth("…")) + "…");
        }

        @Override public void render(GuiContext ctx, int mouseX, int mouseY, boolean selected)
        {
            if (selected)
                RenderUtils.drawOutlinedBox(ctx, x, y, width, height, 0x88487BA5, 0xFF9FD8FF);
            else if (isMouseOver(mouseX, mouseY))
                RenderUtils.drawRect(ctx, x, y, width, height, 0x45B1DBFF);

            ctx.pose().pushMatrix();
            ctx.pose().translate(x, y);
            ctx.pose().scale(contentScale, contentScale);
            renderContents(ctx, (int) (width / contentScale), (int) (height / contentScale));
            ctx.pose().popMatrix();
        }

        private void renderContents(GuiContext ctx, int width, int height)
        {
            int center = width / 2;
            int size = Math.max(1, Math.min(width - 8, height - 29));
            int top = (height - 24 - size) / 2;
            var texture = thumbnails.get(file);
            if (texture != null)
            {
                ctx.blit(RenderPipelines.GUI_TEXTURED, texture.getLeft(), center - size / 2, top,
                        0f, 0f, size, size, size, size);
                if (icon != null)
                    icon.renderAt(ctx, center + size / 2 - icon.getWidth(), top + size - icon.getHeight(), zLevel + 10, false, false);
            }
            else if (icon != null)
                icon.renderAt(ctx, center - icon.getWidth() / 2, top + (size - icon.getHeight()) / 2, zLevel + 10, false, false);
            int labelY = height - (lines.size() == 1 ? 19 : 22);
            for (String line : lines)
            {
                drawCenteredStringWithShadow(ctx, center, labelY, 0xFFFFFFFF, line);
                labelY += 10;
            }
        }

        @Override public void postRenderHovered(GuiContext ctx, int mouseX, int mouseY, boolean selected)
        {
            var tooltip = new ArrayList<String>();
            tooltip.add(entry.getDisplayName());
            RenderUtils.drawHoverText(ctx, mouseX, mouseY, tooltip);
        }
    }
}
