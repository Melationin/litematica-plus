package fi.dy.masa.litematica.printer;

import java.lang.reflect.Method;
import java.util.IdentityHashMap;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import fi.dy.masa.litematica.Litematica;
import plus.PlusConfig.Generic;

/** One outstanding open per printer session. All item movement uses the server's
 * menu and vanilla clicks. No synthetic inventory writes. */
final class ShulkerSupply
{
    private final Map<Item, Integer> demand = new IdentityHashMap<>();
    private final Map<Item, Integer> stock = new IdentityHashMap<>();
    private LocalPlayer owner;
    private ItemStack box = ItemStack.EMPTY;
    private Method open, canSend;
    private Identifier channel;
    private boolean resolved;
    private int slot, age, free, cooldown;
    private ItemStack lastBox = ItemStack.EMPTY;
    private int lastSlot, waitSync;
    boolean waiting() { return owner != null; }

    void clear()
    {
        owner = null;
        box = ItemStack.EMPTY;
        demand.clear();
        stock.clear();
        cooldown = age = waitSync = 0;
        lastBox = ItemStack.EMPTY;
    }

    private void resolve()
    {
        resolved = true;
        if (!FabricLoader.getInstance().isModLoaded("quickshulker")) return;
        try
        {
            var type = Class.forName("net.kyrptonaught.quickshulker.client.ClientUtil");
            var network = Class.forName("net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking");
            canSend = network.getMethod("canSend", Identifier.class);
            channel = (Identifier) Class.forName("net.kyrptonaught.quickshulker.network.OpenShulkerPacket")
                    .getField("OPEN_SHULKER_PACKET").get(null);
            var method = type.getMethod("CheckAndSend", ItemStack.class, int.class);
            if (method.getReturnType() == boolean.class && java.lang.reflect.Modifier.isStatic(method.getModifiers()))
                open = method;
        }
        catch (ReflectiveOperationException | LinkageError e)
        {
            Litematica.LOGGER.warn("QuickShulker Multi open API unavailable", e);
        }
    }

    boolean busy(Minecraft mc)
    {
        if (cooldown > 0) --cooldown;
        if (waitSync > 0 && (!ItemStack.matches(lastBox, mc.player.getInventory().getItem(lastSlot)) || --waitSync == 0))
        {
            lastBox = ItemStack.EMPTY;
            waitSync = 0;
        }
        if (owner == null) return false;
        if (owner != mc.player || !Generic.PRINTER_SHULKER.getBooleanValue() || ++age > 100 ||
                owner.containerMenu != owner.inventoryMenu && !(owner.containerMenu instanceof ShulkerBoxMenu))
        {
            clear();
            cooldown = 100;
        }
        return owner != null;
    }

    private static boolean box(ItemStack stack)
    {
        return stack.getItem() instanceof BlockItem item && item.getBlock() instanceof ShulkerBoxBlock;
    }

    boolean check(Minecraft mc, PredictedInventory backpack)
    {
        if (cooldown > 0 || !mc.player.inventoryMenu.getCarried().isEmpty()) return false;
        if (!resolved) resolve();
        if (open == null) return false;
        stock.clear();
        demand.clear();
        boolean found = false;
        free = 0;
        for (int i = 0; i < 36; ++i)
        {
            var stack = backpack.stock(i);
            if (stack.isEmpty()) ++free;
            else if (box(stack)) found = true;
            else stock.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
        return found && free > 0;
    }

    void include(Map<Item, Integer> counts)
    {
        counts.forEach((item, n) -> demand.merge(item, n, Integer::sum));
    }

    private int need(Item item)
    {
        return demand.getOrDefault(item, 0) - stock.getOrDefault(item, 0);
    }

    boolean open(Minecraft mc)
    {
        if (demand.isEmpty()) return false;
        int best = 0;
        var inv = mc.player.getInventory();
        for (int i = 0; i < 36; ++i)
        {
            var stack = inv.getItem(i);
            if (!box(stack) || i == lastSlot && waitSync > 0) continue;
            var contents = stack.get(DataComponents.CONTAINER);
            if (contents == null) continue;
            int score = 0, wanted = 0;
            var seen = new IdentityHashMap<Item, Boolean>();
            for (var entry : contents.nonEmptyItems())
            {
                Item item = entry.item().value();
                if (need(item) <= 0 || seen.put(item, true) != null) continue;
                int remaining = stock.getOrDefault(item, 0);
                ++wanted;
                if (remaining <= 12) score += remaining == 0 ? 32 : 1;
            }
            // Don't spend a round trip on a partial refill while every
            // material is still on hand. Let consumption free another slot.
            if (wanted > free && score < 32) continue;
            if (score > best)
            {
                best = score;
                slot = i;
            }
        }
        if (best == 0) return false;
        box = inv.getItem(slot).copy();
        try
        {
            if (!Boolean.TRUE.equals(canSend.invoke(null, channel)))
            {
                clear();
                cooldown = 100;
                return false;
            }
            if (Boolean.TRUE.equals(open.invoke(null, box, slot < 9 ? slot + 36 : slot)))
            {
                owner = mc.player;
                age = 0;
                return true;
            }
        }
        catch (ReflectiveOperationException | LinkageError e)
        {
            Litematica.LOGGER.warn("Could not open printer supply box", e);
        }
        clear();
        cooldown = 100;
        return false;
    }

    boolean receive(Minecraft mc, int id)
    {
        if (owner == null || owner != mc.player || mc.gameMode == null ||
                !(owner.containerMenu instanceof ShulkerBoxMenu menu) || menu.containerId != id ||
                !Generic.PRINTER_ENABLED.getBooleanValue() || !Generic.PRINTER_SHULKER.getBooleanValue()) return false;
        if (!menu.getCarried().isEmpty() || !ItemStack.matches(owner.getInventory().getItem(slot), box) ||
                !box.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY).equals(
                        ItemContainerContents.fromItems(menu.getItems().subList(0, 27))))
        {
            Litematica.LOGGER.warn("Printer supply contents changed during open, slot {}", slot);
            clear();
            cooldown = 40;
            return false;
        }

        int moved = 0;
        // Give each missing material a stack before spending free slots on duplicates.
        for (int pass = 0; pass < 3 && free > 0; ++pass)
        {
            var seen = new IdentityHashMap<Item, Boolean>();
            for (int i = 0; i < 27 && free > 0; ++i)
            {
                var stack = menu.getSlot(i).getItem();
                Item item = stack.getItem();
                if (stack.isEmpty() || need(item) <= 0 || !ItemStack.isSameItemSameComponents(stack, new ItemStack(item))) continue;
                if (pass == 0 && stock.getOrDefault(item, 0) > 0) continue;
                if (pass < 2 && seen.put(item, true) != null) continue;
                int count = stack.getCount();
                mc.gameMode.handleContainerInput(id, i, 0, ContainerInput.QUICK_MOVE, owner);
                int amount = count - menu.getSlot(i).getItem().getCount();
                if (amount <= 0) continue;
                stock.merge(item, amount, Integer::sum);
                --free;
                ++moved;
            }
        }
        Litematica.LOGGER.info("Printer shulker restock slot {} after {} ticks, {} transfers", slot, age, moved);
        var prior = box;
        owner.closeContainer();
        clear();
        lastBox = prior;
        lastSlot = slot;
        waitSync = moved == 0 ? 0 : 40;
        cooldown = moved == 0 ? 40 : 2;
        return true;
    }
}
