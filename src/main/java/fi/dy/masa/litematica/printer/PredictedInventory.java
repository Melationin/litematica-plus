package fi.dy.masa.litematica.printer;

import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import fi.dy.masa.litematica.util.InventoryUtils;

/** Client-thread shadow of the 36 storage slots. Never writes server updates
 * into the player inventory. Only ordinary vanilla swaps change the live slots. */
final class PredictedInventory
{
    // During rapid use an earlier correction may describe a slot while its
    // material was borrowed. Only rebase a disagreement after a quiet period.
    private static final int SETTLE_TICKS = 12;
    private final ItemStack[] stacks = new ItemStack[36];
    private final long[] modified = new long[36];
    private Inventory inventory;
    private long tick;
    private int borrowed = -1;
    private int hand;

    void clear()
    {
        inventory = null;
        borrowed = -1;
        Arrays.fill(stacks, null);
    }

    boolean sync(Inventory current, long now)
    {
        if (inventory != current) clear();
        inventory = current;
        tick = now;
        boolean changed = false;
        for (int i = 0; i < stacks.length; ++i)
        {
            var live = inventory.getItem(i);
            if (stacks[i] != null && (ItemStack.matches(stacks[i], live) || tick - modified[i] < SETTLE_TICKS)) continue;
            stacks[i] = live.copy();
            changed = true;
        }
        return changed;
    }

    // Restocking runs before any hand swap. The server processes the open
    // after our earlier uses, even if their count updates are still in flight.
    ItemStack stock(int slot)
    {
        return stacks[slot];
    }

    private boolean matches(int slot, ItemStack material)
    {
        return ItemStack.isSameItemSameComponents(stacks[slot], material) &&
                ItemStack.isSameItemSameComponents(inventory.getItem(slot), material);
    }

    int find(ItemStack material)
    {
        int selected = inventory.getSelectedSlot();
        if (matches(selected, material)) return selected;
        for (int i = 0; i < stacks.length; ++i)
            if (matches(i, material)) return i;
        return -1;
    }

    boolean select(Minecraft mc, int source, ItemStack material)
    {
        if (borrowed >= 0 && source != hand)
        {
            if (source == borrowed) source = hand;
            restore(mc);
        }
        if (source < 9)
        {
            inventory.setSelectedSlot(source);
            return true;
        }
        hand = InventoryUtils.getPickBlockTargetSlot(mc.player);
        if (hand < 0) return false;
        inventory.setSelectedSlot(hand);
        mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId, source, hand, ContainerInput.SWAP, mc.player);
        if (!ItemStack.isSameItemSameComponents(inventory.getItem(hand), material)) return false;
        borrowed = source;
        swapPrediction(source);
        return true;
    }

    // Keep one borrowed stack for the whole material batch. Restore it before
    // the next material or the tick boundary, so delayed snapshots describe
    // the same slot layout even while item counts are still in flight.
    void restore(Minecraft mc)
    {
        if (borrowed < 0) return;
        int slot = borrowed;
        borrowed = -1;
        if (mc.player == null || mc.player.getInventory() != inventory || mc.player.containerMenu != mc.player.inventoryMenu)
        {
            clear();
            return;
        }
        mc.gameMode.handleContainerInput(mc.player.inventoryMenu.containerId, slot, hand, ContainerInput.SWAP, mc.player);
        swapPrediction(slot);
    }

    private void swapPrediction(int slot)
    {
        var previous = stacks[hand];
        stacks[hand] = stacks[slot];
        stacks[slot] = previous;
        modified[hand] = modified[slot] = tick;
    }

    void consume(int slot, int count)
    {
        if (count <= 0) return;
        stacks[slot].shrink(count);
        modified[slot] = tick;
    }
}
