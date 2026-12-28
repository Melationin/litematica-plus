package smoke;

import java.nio.file.Path;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import io.netty.channel.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.GameType;
import java.util.LinkedHashMap;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.printer.Printer;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;

/** Test-only latency on the integrated client's local transport. */
final class AccuracySmoke
{
    private static final class Delay extends ChannelDuplexHandler
    {
        volatile int ms;
        volatile int requests, acknowledgements, clicks, selections, opens;
        private int writes, reads;
        void install(Connection connection)
        {
            try
            {
                var field = Connection.class.getDeclaredField("channel");
                field.setAccessible(true);
                var pipeline = ((Channel) field.get(connection)).pipeline();
                System.out.println("TRANSPORT pipeline=" + pipeline.names());
                pipeline.addBefore(pipeline.context(connection).name(), "smoke-delay", this);
            }
            catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        }

        private void later(ChannelHandlerContext ctx, Runnable action)
        {
            int delay = ms;
            if (delay == 0) action.run();
            else ctx.executor().schedule(action, delay, TimeUnit.MILLISECONDS);
        }

        @Override public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise)
        {
            later(ctx, () ->
            {
                if (++writes <= 2) System.out.println("TRANSPORT write " + message.getClass());
                if (message instanceof net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket) ++selections;
                if (message instanceof net.minecraft.network.protocol.game.ServerboundContainerClickPacket) ++clicks;
                if (message instanceof net.minecraft.network.protocol.game.ServerboundUseItemOnPacket) ++requests;
                ctx.write(message, promise);
            });
        }
        @Override public void flush(ChannelHandlerContext ctx) { later(ctx, ctx::flush); }
        @Override public void channelRead(ChannelHandlerContext ctx, Object message)
        {
            later(ctx, () ->
            {
                if (++reads <= 2) System.out.println("TRANSPORT read " + message.getClass());
                if (message instanceof net.minecraft.network.protocol.game.ClientboundOpenScreenPacket) ++opens;
                if (message instanceof net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket) ++acknowledgements;
                ctx.fireChannelRead(message);
            });
        }
        @Override public void channelReadComplete(ChannelHandlerContext ctx) { later(ctx, ctx::fireChannelReadComplete); }
    }

    private final Delay delay = new Delay();
    private int ticks, errors;
    private long start;
    private int initialRequests, initialAcks;
    private LitematicaSchematic schematic;
    private SchematicPlacement placement;
    private BlockPos origin, base;
    private boolean survival;
    private final boolean boxes = Boolean.getBoolean("mesh.shulker");
    private int opened, paused;
    private static final net.minecraft.core.component.DataComponentType<net.minecraft.world.item.component.ItemContainerContents>
            CONTENTS = net.minecraft.core.component.DataComponents.CONTAINER;
    private final LinkedHashMap<Item, Integer> supplies = new LinkedHashMap<>();
    private int swaps, selections;
    private static int boxCount(net.minecraft.world.entity.player.Player player)
    {
        int count = 0;
        for (int i = 0; i < 36; ++i)
            if (player.getInventory().getItem(i).getItem() instanceof net.minecraft.world.item.BlockItem item &&
                    item.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock) ++count;
        return count;
    }
    private static int inventory(net.minecraft.world.entity.player.Player player)
    {
        int count = 0;
        for (int i = 0; i < 36; ++i)
        {
            var stack = player.getInventory().getItem(i);
            if (stack.has(CONTENTS))
            {
                for (var entry : stack.get(CONTENTS).nonEmptyItems()) count += entry.count();
            }
            else if (!(stack.getItem() instanceof net.minecraft.world.item.BlockItem block &&
                    block.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock))
                count += stack.getCount();
        }
        return count;
    }
    private CompletableFuture<Integer> result;

    void tick(Minecraft mc)
    {
        ++ticks;
        var server = mc.getSingleplayerServer();
        var manager = DataManager.getSchematicPlacementManager();
        var id = mc.player.getUUID();
        if (ticks == 35)
        {
            Configs.Visuals.ENABLE_RENDERING.setBooleanValue(true);
            plus.PlusConfig.Generic.PRINTER_ENABLED.setBooleanValue(false);
            plus.PlusConfig.Generic.PRINTER_SELECTED_ONLY.setBooleanValue(true);
            plus.PlusConfig.Generic.PRINTER_UNLIMITED.setBooleanValue(true);
            // Exercise the optional integration even on the ordinary classpath
            // without QuickShulker. In that case only loose stock is available.
            plus.PlusConfig.Generic.PRINTER_SHULKER.setBooleanValue(true);
            plus.PlusConfig.Generic.PRINTER_RANGE.setIntegerValue(64);
            plus.PlusConfig.Generic.PRINTER_AIR_PLACE.setBooleanValue(true);
            var file = Path.of("../../src/smoke/mixed.litematic");
            schematic = LitematicaSchematic.createFromFile(file.getParent(), file.getFileName().toString());
            if (schematic == null) throw new AssertionError(file);
            delay.install(mc.getConnection().getConnection());
            base = mc.player.blockPosition().above(8);
            survival = schematic.getMetadata().getTotalBlocks() == 2304;
            if (survival)
            {
                plus.PlusConfig.Generic.PRINTER_RANGE.setIntegerValue(4);
                var blocks = schematic.getSubRegionContainer("Mixed");
                for (int y = 0; y < 4; ++y)
                    for (int z = 0; z < 3; ++z)
                        for (int x = 0; x < 192; ++x)
                            supplies.merge(blocks.get(x,y,z).getBlock().asItem(), 1, Integer::sum);
                if (supplies.size() != 18 || supplies.values().stream().anyMatch(n -> n != 128))
                    throw new AssertionError("Unexpected materials: " + supplies);
            }
            else server.execute(() -> server.getPlayerList().getPlayer(id).getAttribute(Attributes.BLOCK_INTERACTION_RANGE).setBaseValue(64));
        }
        if (ticks < 60) return;
        int duration = survival ? 220 : 100;
        int round = (ticks - 60) / duration;
        int t = (ticks - 60) % duration;
        if (round >= (boxes ? 6 : 3))
        {
            if (errors != 0) throw new AssertionError("Accuracy errors=" + errors);
            System.out.println(boxes ? "SHULKER conservation and hover accuracy PASS" : "ACCURACY PASS");
            mc.stop();
            return;
        }
        if (t == 0)
        {
            delay.ms = (round % 3) * 75;
            paused = 0;
            origin = survival ? base.above(round * 8) : mc.player.blockPosition().offset(-16, 7 + round * 10, -16);
            if (survival)
            {
                server.execute(() ->
                {
                    var player = server.getPlayerList().getPlayer(id);
                    player.setGameMode(GameType.SURVIVAL);
                    player.getAbilities().mayfly = true;
                    player.getAbilities().flying = true;
                    player.onUpdateAbilities();
                    player.teleportTo(origin.getX() + 0.5, origin.getY() + 0.4, origin.getZ() - 0.5);
                    var inv = player.getInventory();
                    inv.clearContent();
                    int i = 0;
                    if (boxes)
                    {
                        for (int slot : new int[]{10, 26})
                        {
                            var box = new ItemStack(net.minecraft.world.item.Items.SHULKER_BOX);
                            box.set(CONTENTS, net.minecraft.world.item.component.ItemContainerContents.fromItems(
                                    supplies.keySet().stream().map(item -> new ItemStack(item, 64)).toList()));
                            inv.setItem(slot, box);
                        }
                    }
                    else for (var item : supplies.keySet())
                    {
                        inv.setItem(i, new ItemStack(item, 64));
                        inv.setItem(i + 18, new ItemStack(item, 64));
                        ++i;
                    }
                    player.inventoryMenu.broadcastChanges();
                });
                opened = delay.opens;
                swaps = delay.clicks;
                selections = delay.selections;
            }
            if (placement != null) manager.removeSchematicPlacement(placement);
            placement = SchematicPlacement.createFor(schematic, origin, "Mixed", true, true);
            manager.addSchematicPlacement(placement, false);
            manager.setSelectedSchematicPlacement(placement);
            start = Printer.INSTANCE.attempts();
            initialRequests = delay.requests;
            initialAcks = delay.acknowledgements;
        }
        if (survival && t >= 25 && t <= 178)
        {
            if (t == 25 && ((!boxes && inventory(mc.player) != 2304) || mc.player.getAbilities().instabuild ||
                    !mc.player.getAbilities().flying || mc.player.blockInteractionRange() > 4.5))
                throw new AssertionError("Survival setup: " + inventory(mc.player) + " reach=" + mc.player.blockInteractionRange());
            if (boxes && round >= 3 && Printer.INSTANCE.awaitingShulker()) ++paused;
            mc.player.setDeltaMovement(0, 0, 0);
            mc.player.setPos(origin.getX() + 0.5 + Math.min(191, Math.max(0, t - 25 - paused) * 1.5),
                    origin.getY() + 0.4, origin.getZ() - 0.5);
        }
        if (t >= 5 && t < (survival ? 160 : 46)) mc.player.setYRot(t * 37.0f);
        if (boxes && t == 13 && inventory(mc.player) != 2304) throw new AssertionError("Box setup");
        if (t == (boxes ? 13 : survival ? 25 : 10)) plus.PlusConfig.Generic.PRINTER_ENABLED.setBooleanValue(true);
        if (t == (survival ? 180 : 50)) plus.PlusConfig.Generic.PRINTER_ENABLED.setBooleanValue(false);
        if (t == duration - 30)
        {
            long sent = Printer.INSTANCE.attempts() - start;
            int requests = delay.requests - initialRequests;
            int acks = delay.acknowledgements - initialAcks;
            System.out.println("TRANSPORT packets=" + requests + " acknowledgements=" + acks);
            if (requests != sent || acks == 0) throw new AssertionError("Missing transport events");
            int clientLeft = inventory(mc.player);
            int clientBoxes = boxCount(mc.player);
            result = server.submit(() ->
            {
                var blocks = schematic.getSubRegionContainer("Mixed");
                int missing = 0, wrong = 0, state = 0;
                var breakdown = new TreeMap<String, Integer>();
                for (int y = 0; y < (survival ? 4 : 8); ++y)
                    for (int z = 0; z < (survival ? 3 : 32); ++z)
                        for (int x = 0; x < (survival ? 192 : 32); ++x)
                        {
                            var expected = blocks.get(x, y, z);
                            var actual = server.overworld().getBlockState(origin.offset(x, y, z));
                            if (actual == expected) continue;
                            if (actual.isAir()) ++missing;
                            else if (actual.getBlock() != expected.getBlock()) ++wrong;
                            else ++state;
                            breakdown.merge(expected + " -> " + actual, 1, Integer::sum);
                        }
                System.out.println("ACCURACY rtt=" + (round % 3) * 150 + " sent=" + sent + " missing=" + missing +
                        " wrong=" + wrong + " state=" + state + " types=" + breakdown.size());
                breakdown.entrySet().stream().limit(5).forEach(e -> System.out.println("MISMATCH " + e));
                if (survival)
                {
                    if (boxes) System.out.println("SHULKER opens=" + (delay.opens - opened) + " paused=" + paused);
                    int left = inventory(server.getPlayerList().getPlayer(id));
                    System.out.println("BACKPACK swaps=" + (delay.clicks - swaps) + " selections=" + (delay.selections - selections) + " client=" + clientLeft + " server=" + left);
                    if (boxes && round < 3)
                    {
                        // Continuous-flight benchmark: record gaps and enforce conservation even if
                        // the player leaves reach while the remote menu is being opened.
                        if (left != missing || clientLeft != left) ++wrong;
                        System.out.println("CONTINUOUS flight gaps=" + missing);
                    }
                    else if (left != 0 || clientLeft != 0) ++wrong;
                    if (boxes && (clientBoxes != 2 || boxCount(server.getPlayerList().getPlayer(id)) != 2)) ++wrong;
                    if (delay.clicks == swaps || delay.opens - opened != (boxes ? 2 : 0)) ++wrong;
                }
                return wrong + state + (boxes && round < 3 ? 0 : missing);
            });
        }
        if (t == duration - 5) errors += result.join();
    }
}
