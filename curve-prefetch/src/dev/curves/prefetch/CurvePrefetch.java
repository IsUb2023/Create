package dev.curves.prefetch;

import java.util.WeakHashMap;

import com.mojang.logging.LogUtils;
import com.simibubi.create.content.trains.track.BezierConnection;
import com.simibubi.create.content.trains.track.TrackBlockEntity;

import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.ChunkTicketLevelUpdatedEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;

/** Server-only hints. No replacement of Create's block checks or normal chunk access. */
@Mod(value = "create_curve_prefetch", dist = Dist.DEDICATED_SERVER)
public final class CurvePrefetch {
    private static final int TTL = 14;
    private static final TicketType<Long> HINT =
        TicketType.create("create_curve_prefetch", Long::compare, TTL);
    private final WeakHashMap<ServerLevel, Window> levels = new WeakHashMap<>();

    public CurvePrefetch() {
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(this::changed);
        bus.addListener(this::loaded);
        bus.addListener(this::unloaded);
        bus.addListener(this::before);
        bus.addListener(this::after);
        bus.addListener(this::closed);
        LogUtils.getLogger().info("[CurvePrefetch] Active, FULL only, TTL={} ticks", TTL);
    }

    private Window window(ServerLevel level) {
        return levels.computeIfAbsent(level, key -> new Window());
    }

    // Only a promotion to block ticking can schedule work. A passive FULL ticket
    // has level 33, so its target cannot propagate the request along a railway.
    private void changed(ChunkTicketLevelUpdatedEvent event) {
        var level = event.getLevel();
        if (!level.getServer().isSameThread()) return;
        boolean was = ChunkLevel.isBlockTicking(event.getOldTicketLevel());
        boolean now = ChunkLevel.isBlockTicking(event.getNewTicketLevel());
        if (was == now) return;
        var state = window(level);
        long owner = event.getChunkPos();
        if (now) state.offer(owner, level.getServer().getTickCount());
        else state.pending.remove(owner);
    }

    private void loaded(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && level.getServer().isSameThread()
            && event.getChunk() instanceof LevelChunk chunk
            && chunk.getFullStatus().isOrAfter(net.minecraft.server.level.FullChunkStatus.BLOCK_TICKING)) {
            window(level).offer(chunk.getPos().toLong(), level.getServer().getTickCount());
        }
    }

    private void unloaded(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level && level.getServer().isSameThread()) {
            var state = levels.get(level);
            if (state != null) state.pending.remove(event.getChunk().getPos().toLong());
        }
    }

    private void closed(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level && level.getServer().isSameThread())
            levels.remove(level);
    }

    private void before(LevelTickEvent.Pre e) { tick(e); }
    private void after(LevelTickEvent.Post e) { tick(e); }

    private void tick(LevelTickEvent event) {
        if (!(event.getLevel() instanceof ServerLevel level)) return;
        var server = level.getServer();
        if (!server.isSameThread() || !server.isRunning()) return;
        var state = levels.get(level);
        if (state != null && !state.disabled) {
            try {
                state.drain(level);
            } catch (RuntimeException error) {
                state.disabled = true;
                state.pending.clear();
                LogUtils.getLogger().warn("[CurvePrefetch] Disabling hints in {} after a failure",
                    level.dimension().location(), error);
            }
        }
    }

    private static final class Window {
        // Only chunk coordinates and deadlines survive the tick. No world, BE or future references.
        final Long2IntLinkedOpenHashMap pending = new Long2IntLinkedOpenHashMap();
        final Long2IntLinkedOpenHashMap recent = new Long2IntLinkedOpenHashMap();
        final LongOpenHashSet cells = new LongOpenHashSet();
        boolean disabled;
        int last = -1, budget, scans, curves, issued, capped, loaded, skipped, observed, lastReport;

        void offer(long pos, int tick) {
            if (disabled || pending.containsKey(pos)) return;
            if (pending.size() >= 256) { capped++; return; }
            pending.put(pos, tick + 12);
        }

        void drain(ServerLevel level) {
            var server = level.getServer();
            var source = level.getChunkSource();
            int tick = server.getTickCount();
            if (last != tick) {
                last = tick;
                long mean = server.getAverageTickTimeNanos();
                budget = mean >= 50_000_000L ? 0 : mean >= 42_000_000L ? 1 : 3;
                scans = 48;
                curves = 12;
                while (!recent.isEmpty() && tick - recent.get(recent.firstLongKey()) >= 0)
                    recent.removeFirstInt();
                if (tick - lastReport >= 600) {
                    if (issued + observed + capped + skipped > 0)
                        LogUtils.getLogger().info("[CurvePrefetch] {} curves={} ready={} issued={} active={} capped={} skipped={}",
                            level.dimension().location(), observed, loaded, issued, recent.size(), capped, skipped);
                    issued = observed = loaded = capped = skipped = 0;
                    lastReport = tick;
                }
            }
            int remaining = Math.min(scans, pending.size());
            while (remaining-- > 0) {
                scans--;
                long pos = pending.firstLongKey();
                int deadline = pending.removeFirstInt();
                if (tick - deadline >= 0 || budget == 0 || curves == 0 || recent.size() >= 24) {
                    skipped++;
                    continue;
                }
                var chunk = source.getChunkNow(ChunkPos.getX(pos), ChunkPos.getZ(pos));
                if (chunk == null || !chunk.getFullStatus().isOrAfter(net.minecraft.server.level.FullChunkStatus.BLOCK_TICKING)) {
                    pending.put(pos, deadline);
                    continue;
                }
                for (var entity : chunk.getBlockEntities().values()) {
                    if (!(entity instanceof TrackBlockEntity track) || track.isRemoved() || track.getLevel() != level) continue;
                    for (var curve : track.getConnections().values()) {
                        if (curves == 0 || budget == 0 || recent.size() >= 24) break;
                        if (curve == null || curve.getClass() != BezierConnection.class || !curve.isPrimary()
                            || !track.getBlockPos().equals(curve.bePositions.getFirst())) continue;
                        curves--;
                        observed++;
                        collect(curve, pos);
                        for (var it = cells.iterator(); it.hasNext() && budget > 0 && recent.size() < 24;) {
                            long target = it.nextLong();
                            if (recent.containsKey(target)) continue;
                            if (source.getChunkNow(ChunkPos.getX(target), ChunkPos.getZ(target)) != null) {
                                loaded++;
                                continue;
                            }
                            // The normal distance manager owns expiration. Never wait here.
                            source.addRegionTicket(HINT, new ChunkPos(target), 0, target);
                            recent.put(target, tick + TTL + 2);
                            issued++;
                            budget--;
                        }
                    }
                    if (curves == 0 || budget == 0 || recent.size() >= 24) break;
                }
            }
        }

        void collect(BezierConnection curve, long owner) {
            cells.clear();
            var origin = curve.bePositions.getFirst();
            if (curve.getSegmentCount() > 512) return;
            for (var offset : curve.rasterise().keySet()) {
                int x = (origin.getX() + offset.getFirst()) >> 4;
                int z = (origin.getZ() + offset.getSecond()) >> 4;
                int radius = Math.max(Math.abs(x - ChunkPos.getX(owner)), Math.abs(z - ChunkPos.getZ(owner)));
                if (radius > 0 && radius <= 8) cells.add(ChunkPos.asLong(x, z));
            }
        }
    }
}
