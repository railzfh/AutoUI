package dev.autoui.logistics;

import dev.autoui.canvas.blueprint.WorkflowBlueprint;
import io.netty.buffer.Unpooled;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.item.ItemStack;

import java.util.List;
import java.util.UUID;

/** Exercise the same world graph while the dispatch fixture holds a real, named stack in escrow. */
final class ScaleRoundTrip {
    static void verify(GameTestHelper helper, FactoryControllerGameTests.Fixture f, int heldEdge, ItemStack stock) {
        var registries = f.level.registryAccess();
        var restored = LiveLineData.load(f.data.save(new CompoundTag(), registries), registries);
        var storage = f.level.getDataStorage();
        storage.set(LiveLineData.FILE_ID, restored);
        LiveLineData.get(f.level);
        try {
            verifyLoaded(helper, f, restored.findController(f.hostId), heldEdge, stock);
        } finally {
            storage.set(LiveLineData.FILE_ID, f.data);
            LiveLineData.get(f.level);
        }
    }

    private static void verifyLoaded(GameTestHelper helper, FactoryControllerGameTests.Fixture f,
                                     LiveLineData.PlayerLines owner, int heldEdge, ItemStack stock) {
        var registries = f.level.registryAccess();
        var line = owner.active();
        helper.assertTrue(ItemStack.matches(stock, line.dag.edge(heldEdge).pending), "v12 restored the original stable escrow");
        var scope = ControllerAccess.activeGraph(f.owner).scope();
        var token = GraphGameTestEdits.token(f.owner);
        var reply = DagLineView.reply(scope, owner, line, "ok", LiveLineService.Readiness.READY, -1);
        var batch = DagGraphPages.reply(reply, null);
        helper.assertTrue(batch.size() > 1, "the persisted large graph spans multiple real v29 pages");
        var inbox = new PagedWire.Inbox();
        var ticket = UUID.randomUUID();
        List<PagedWire.Page> complete = null;
        int totalBytes = 0, largestPage = 0;
        for (int i = batch.size() - 1; i >= 0; i--) {
            var page = batch.page(PagedWire.Kind.READ, 1L, token, reply.lineId(), reply.revision(), ticket, i);
            var buf = new FriendlyByteBuf(Unpooled.buffer());
            try {
                PagedWire.Page.CODEC.encode(buf, page);
                totalBytes += buf.readableBytes();
                largestPage = Math.max(largestPage, buf.readableBytes());
                helper.assertTrue(buf.readableBytes() <= PagedWire.MAX_PAGE_BYTES, "page fits including metadata");
                var decodedPage = PagedWire.Page.CODEC.decode(buf);
                helper.assertValueEqual(decodedPage.host(), token, "page retains the physical host and session");
                complete = inbox.accept(decodedPage, batch.size() - i);
                helper.assertTrue((complete != null) == (i == 0), "only a complete revision is visible");
            } finally {
                buf.release();
            }
        }
        var view = DagGraphPages.decode(complete, registries).reply();
        helper.assertValueEqual(view, reply, "every view and stable identifier survived the paged codec");
        var blueprint = WorkflowBlueprint.fromSnapshot("Scale", DagLineView.snapshot(f.owner, owner));
        var decoded = WorkflowBlueprint.decode(blueprint.toCompactJson(), registries);
        helper.assertTrue(decoded.isSuccess(), "v12 portable export can be imported");
        var portable = decoded.blueprint().graph();
        var received = view.graph();
        helper.assertValueEqual(received.depth(), 39, "page assembly retains 39 layers");
        helper.assertValueEqual(portable.nodes().size(), 500, "portable export retained all nodes");
        helper.assertValueEqual(portable.edges().size(), 1000, "portable export retained all edges");
        for (var edge : line.dag.graph.edges()) {
            helper.assertValueEqual(received.edgeById(edge.id()), edge, "wire stable edge");
            helper.assertValueEqual(portable.edgeById(edge.id()), edge, "blueprint stable edge");
        }
        com.mojang.logging.LogUtils.getLogger().info("Scale round trip: {} nodes, {} edges, {} layers, {} pages, {} wire bytes, largest page {} bytes",
                portable.nodes().size(), portable.edges().size(), received.depth(), batch.size(), totalBytes, largestPage);
    }
}
