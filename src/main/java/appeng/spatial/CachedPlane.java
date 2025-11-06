/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2015, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package appeng.spatial;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.ScheduledTick;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;

import appeng.api.ids.AETags;
import appeng.api.movable.BlockEntityMoveStrategies;
import appeng.api.movable.IBlockEntityMoveStrategy;
import appeng.core.AEConfig;
import appeng.core.AELog;
import appeng.core.definitions.AEBlocks;
import appeng.server.services.compass.CompassService;
import appeng.util.Platform;

public class CachedPlane {
    private final int x_size;
    private final int z_size;
    private final int cx_size;
    private final int cz_size;
    private final int x_offset;
    private final int y_offset;
    private final int z_offset;
    private final int y_size;
    private final LevelChunk[][] myChunks;
    private final Column[][] myColumns;
    private final List<BlockEntityMoveRecord> blockEntities = new ArrayList<>();
    private final List<ScheduledTick<Block>> ticks = new ArrayList<>();
    private final ServerLevel level;
    private final List<BlockPos> updates = new ArrayList<>();
    private final BlockState matrixBlockState;
    private final List<PoiMoveRecord> poiMoveRecords = new ArrayList<>();
    
    // Cache for blacklist checks to avoid repeated tag/set lookups for the same blocks
    // This provides massive performance improvements for large spatial storage operations
    // as the same block types are typically checked thousands of times.
    // Memory usage is minimal (< 1KB for typical modpacks with ~100-200 unique blocks per area)
    private static final Map<Block, Boolean> blacklistCache = new HashMap<>();
    private static int cacheVersion = 0;

    public CachedPlane(ServerLevel level, int minX, int minY, int minZ, int maxX,
            int maxY, int maxZ) {

        Block matrixFrameBlock = AEBlocks.MATRIX_FRAME.block();
        if (matrixFrameBlock != null) {
            this.matrixBlockState = matrixFrameBlock.defaultBlockState();
        } else {
            this.matrixBlockState = null;
        }

        this.level = level;

        this.x_size = maxX - minX + 1;
        this.y_size = maxY - minY + 1;
        this.z_size = maxZ - minZ + 1;

        this.x_offset = minX;
        this.y_offset = minY;
        this.z_offset = minZ;

        final int minCX = minX >> 4;
        final int minCY = minY >> 4;
        final int minCZ = minZ >> 4;
        final int maxCX = maxX >> 4;
        final int maxCY = maxY >> 4;
        final int maxCZ = maxZ >> 4;

        this.cx_size = maxCX - minCX + 1;
        final int cy_size = maxCY - minCY + 1;
        this.cz_size = maxCZ - minCZ + 1;

        this.myChunks = new LevelChunk[this.cx_size][this.cz_size];
        this.myColumns = new Column[this.x_size][this.z_size];

        for (int x = 0; x < this.x_size; x++) {
            for (int z = 0; z < this.z_size; z++) {
                this.myColumns[x][z] = new Column(level.getChunk(minX + x >> 4, minZ + z >> 4), minX + x & 0xF,
                        minZ + z & 0xF);
            }
        }

        long blockEntitySerializationStart = System.nanoTime();
        
        // Collect all block entities to process
        record BlockEntityToProcess(BlockEntity blockEntity, BlockPos pos, LevelChunk chunk) {}
        List<BlockEntityToProcess> blockEntitiesToProcess = new ArrayList<>();
        
        for (int cx = 0; cx < this.cx_size; cx++) {
            for (int cz = 0; cz < this.cz_size; cz++) {
                final LevelChunk c = level.getChunk(minCX + cx, minCZ + cz);
                this.myChunks[cx][cz] = c;

                // Make a copy of the BE list in the chunk
                var rawBlockEntities = new ArrayList<>(c.getBlockEntities().entrySet());
                for (var entry : rawBlockEntities) {
                    var blockEntity = entry.getValue();
                    var pos = blockEntity.getBlockPos();
                    
                    if (pos.getX() >= minX && pos.getX() <= maxX && pos.getY() >= minY && pos.getY() <= maxY
                            && pos.getZ() >= minZ && pos.getZ() <= maxZ) {
                        
                        // Skip blacklisted blocks
                        if (isBlacklisted(blockEntity.getBlockState())) {
                            continue;
                        }
                        
                        blockEntitiesToProcess.add(new BlockEntityToProcess(blockEntity, entry.getKey(), c));
                    }
                }
            }
        }
        
        // Serialize block entities (parallel or sequential based on config)
        boolean useParallel = AEConfig.instance().isSpatialParallelSerializationEnabled() && blockEntitiesToProcess.size() > 4;
        var stream = useParallel ? blockEntitiesToProcess.parallelStream() : blockEntitiesToProcess.stream();
        
        // Use concurrent collections for thread safety in parallel mode
        var serializedEntities = (useParallel ? new ConcurrentHashMap<BlockPos, SerializedBlockEntity>() 
                                               : new HashMap<BlockPos, SerializedBlockEntity>());
        var entitiesToSkip = (useParallel ? ConcurrentHashMap.<BlockPos>newKeySet() 
                                          : new java.util.HashSet<BlockPos>());
        
        stream.forEach(beData -> {
            var blockEntity = beData.blockEntity();
            var pos = beData.pos();
            var chunk = beData.chunk();
            
            try {
                var strategy = BlockEntityMoveStrategies.get(blockEntity);
                
                // Time the serialization
                long beStartTime = System.nanoTime();
                var savedData = strategy.beginMove(blockEntity);
                long beEndTime = System.nanoTime();
                long beDuration = beEndTime - beStartTime;
                
                // Log slow serialization
                if (beDuration > 1_000_000) {
                    AELog.debug("Slow block entity serialization: %s at %s took %.2fms",
                            blockEntity.getType(), blockEntity.getBlockPos(), beDuration / 1_000_000.0);
                }
                
                var section = chunk.getSection(chunk.getSectionIndex(pos.getY()));
                int sx = pos.getX() & (LevelChunkSection.SECTION_WIDTH - 1);
                int sy = pos.getY() & (LevelChunkSection.SECTION_HEIGHT - 1);
                int sz = pos.getZ() & (LevelChunkSection.SECTION_WIDTH - 1);
                var state = section.getBlockState(sx, sy, sz);
                
                if (savedData != null) {
                    serializedEntities.put(pos, new SerializedBlockEntity(strategy, blockEntity, savedData, pos, state, sx, sy, sz, chunk));
                } else {
                    // Mark for skipping or removal
                    if (state.isAir()) {
                        entitiesToSkip.add(blockEntity.getBlockPos());
                    } else {
                        entitiesToSkip.add(blockEntity.getBlockPos());
                    }
                }
            } catch (Exception e) {
                AELog.warn("Failed to serialize block entity at %s: %s", pos, e);
            }
        });
        
        // Now apply the results on the main thread (must be sequential for world modifications)
        for (var entry : serializedEntities.entrySet()) {
            var data = entry.getValue();
            this.blockEntities.add(new BlockEntityMoveRecord(data.strategy, data.blockEntity, data.savedData, data.pos, data.state));
            
            // Set to AIR and remove from chunk
            data.section.setBlockState(data.sx, data.sy, data.sz, Blocks.AIR.defaultBlockState());
            data.chunk.removeBlockEntity(data.pos);
        }
        
        // Handle entities that need to be skipped
        for (var pos : entitiesToSkip) {
            var state = level.getBlockState(pos);
            if (state.isAir()) {
                level.removeBlock(pos, false);
            } else {
                this.myColumns[pos.getX() - minX][pos.getZ() - minZ].setSkip(pos.getY());
            }
        }
        
        // Collect ticks and POIs from all chunks
        for (int cx = 0; cx < this.cx_size; cx++) {
            for (int cz = 0; cz < this.cz_size; cz++) {
                final LevelChunk c = this.myChunks[cx][cz];
                
                var pending = (LevelChunkTicks<Block>) c.getBlockTicks();
                pending.getAll().forEach(entry -> {
                    var pos = entry.pos();
                    if (pos.getX() >= minX && pos.getX() <= maxX && pos.getY() >= minY && pos.getY() <= maxY
                            && pos.getZ() >= minZ && pos.getZ() <= maxZ) {
                        this.ticks.add(entry);
                    }
                });

                // Find any Villager point of interests that are within this section, remove them and queue
                // re-adding them to the destination locations
                for (int cy = 0; cy < cy_size; ++cy) {
                    var poiSection = level.getPoiManager()
                            .getOrLoad(SectionPos.of(c.getPos(), minCY + cy).asLong())
                            .orElse(null);
                    if (poiSection == null) {
                        continue;
                    }
                    var poiRecords = poiSection
                            .getRecords(poiType -> true, PoiManager.Occupancy.ANY)
                            .iterator();
                    while (poiRecords.hasNext()) {
                        var poiRecord = poiRecords.next();
                        var pos = poiRecord.getPos();
                        if (pos.getX() >= minX && pos.getX() <= maxX && pos.getY() >= minY && pos.getY() <= maxY
                                && pos.getZ() >= minZ && pos.getZ() <= maxZ) {
                            this.poiMoveRecords.add(new PoiMoveRecord(
                                    poiRecord.getPos().offset(-x_offset, -y_offset, -z_offset),
                                    poiRecord.getPoiType()));
                            poiSection.remove(poiRecord.getPos());
                        }
                    }
                }
            }
        }
        
        long blockEntitySerializationEnd = System.nanoTime();
        long blockEntitySerializationDuration = blockEntitySerializationEnd - blockEntitySerializationStart;
        int blockEntityCount = serializedEntities.size();
        if (blockEntityCount > 0) {
            String mode = (AEConfig.instance().isSpatialParallelSerializationEnabled() && blockEntityCount > 4) ? "parallel" : "sequential";
            AELog.info("Block Entity Serialization (%s): %d entities in %.2fms (avg %.2fms per entity)",
                    mode,
                    blockEntityCount,
                    blockEntitySerializationDuration / 1_000_000.0,
                    (blockEntitySerializationDuration / blockEntityCount) / 1_000_000.0);
        }

    }

    void swap(CachedPlane dst) {
        if (dst.x_size == this.x_size && dst.y_size == this.y_size && dst.z_size == this.z_size) {
            AELog.info("Block Copy Scale: " + this.x_size + ", " + this.y_size + ", " + this.z_size);

            long startTime = System.nanoTime();

            for (int x = 0; x < this.x_size; x++) {
                for (int z = 0; z < this.z_size; z++) {
                    final Column srcCol = this.myColumns[x][z];
                    final Column dstCol = dst.myColumns[x][z];

                    for (int y = 0; y < this.y_size; y++) {
                        var src_y = this.y_offset + y;
                        var dst_y = dst.y_offset + y;

                        if (srcCol.doNotSkip(src_y) && dstCol.doNotSkip(dst_y)) {
                            var srcSection = srcCol.getSection(src_y);
                            var dstSection = dstCol.getSection(dst_y);

                            // Cache section-relative coordinates to avoid repeated calculations
                            int srcRelY = SectionPos.sectionRelative(src_y);
                            int dstRelY = SectionPos.sectionRelative(dst_y);

                            var srcState = srcSection.getBlockState(srcCol.x, srcRelY, srcCol.z);
                            if (srcState == CachedPlane.this.matrixBlockState) {
                                srcState = Blocks.AIR.defaultBlockState();
                            }
                            var dstState = dstSection.getBlockState(dstCol.x, dstRelY, dstCol.z);
                            if (dstState == CachedPlane.this.matrixBlockState) {
                                dstState = Blocks.AIR.defaultBlockState();
                            }

                            srcSection.setBlockState(srcCol.x, srcRelY, srcCol.z, dstState);
                            dstSection.setBlockState(dstCol.x, dstRelY, dstCol.z, srcState);
                        } else {
                            this.markForUpdate(this.x_offset + x, src_y, this.z_offset + z);
                            dst.markForUpdate(dst.x_offset + x, dst_y, dst.z_offset + z);
                        }
                    }
                }
            }

            long endTime = System.nanoTime();
            long duration = endTime - startTime;
            AELog.info("Block Copy Time: " + duration);

            for (var moveRecord : this.blockEntities) {
                var pos = moveRecord.blockEntity().getBlockPos();
                dst.addBlockEntity(pos.getX() - this.x_offset, pos.getY() - this.y_offset,
                        pos.getZ() - this.z_offset,
                        moveRecord);
            }

            for (var moveRecord : dst.blockEntities) {
                var pos = moveRecord.blockEntity().getBlockPos();
                this.addBlockEntity(pos.getX() - dst.x_offset, pos.getY() - dst.y_offset,
                        pos.getZ() - dst.z_offset, moveRecord);
            }

            for (var entry : this.ticks) {
                var movedPos = entry.pos().offset(-this.x_offset, -this.y_offset, -this.z_offset);
                dst.addTick(movedPos, entry);
            }

            for (var entry : dst.ticks) {
                var movedPos = entry.pos().offset(-dst.x_offset, -dst.y_offset, -dst.z_offset);
                addTick(movedPos, entry);
            }

            for (var record : this.poiMoveRecords) {
                dst.addPoi(record);
            }

            for (var record : dst.poiMoveRecords) {
                addPoi(record);
            }

            startTime = System.nanoTime();
            this.updateChunks();
            dst.updateChunks();
            endTime = System.nanoTime();

            duration = endTime - startTime;
            AELog.info("Update Time: " + duration);
        }
    }

    private void markForUpdate(int x, int y, int z) {
        this.updates.add(new BlockPos(x, y, z));
        for (Direction d : Direction.values()) {
            this.updates.add(new BlockPos(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ()));
        }
    }

    private void addTick(BlockPos pos, ScheduledTick<Block> tick) {
        this.level.getBlockTicks().schedule(new ScheduledTick<>(
                tick.type(), pos, tick.triggerTick(), tick.priority(), tick.subTickOrder()));
    }

    private void addBlockEntity(int x, int y, int z, BlockEntityMoveRecord moveRecord) {
        try {
            var originalPos = moveRecord.pos();

            var c = this.myColumns[x][z];
            if (!c.doNotSkip(y + this.y_offset)) {
                AELog.warn(
                        "Block entity %s was queued to be moved from %s, but it's position then skipped during the move.",
                        moveRecord.blockEntity(), originalPos);
                return;
            }

            var newPosition = new BlockPos(x + this.x_offset, y + this.y_offset, z + this.z_offset);

            // Restore original block state to the section directly. The chunk would create the BE and notify neighbors.
            var chunk = this.level.getChunk(newPosition);
            var section = chunk.getSection(chunk.getSectionIndex(newPosition.getY()));
            section.setBlockState(
                    newPosition.getX() & (LevelChunkSection.SECTION_WIDTH - 1),
                    newPosition.getY() & (LevelChunkSection.SECTION_HEIGHT - 1),
                    newPosition.getZ() & (LevelChunkSection.SECTION_WIDTH - 1),
                    moveRecord.state);

            var strategy = moveRecord.strategy();
            boolean success;
            try {
                // Time deserialization for comparison with serialization
                long deserializeStart = System.nanoTime();
                success = strategy.completeMove(moveRecord.blockEntity(), moveRecord.state(), moveRecord.savedData(),
                        this.level,
                        newPosition);
                long deserializeEnd = System.nanoTime();
                long deserializeDuration = deserializeEnd - deserializeStart;
                
                // Log slow deserialization (> 1ms) for debugging
                if (deserializeDuration > 1_000_000) {
                    AELog.debug("Slow block entity deserialization: %s at %s took %.2fms",
                            moveRecord.blockEntity().getType(), newPosition, deserializeDuration / 1_000_000.0);
                }
            } catch (Throwable e) {
                AELog.warn(e);
                success = false;
            }

            if (!success) {
                attemptRecovery(x, y, z, moveRecord, c);
            }
        } catch (Throwable e) {
            AELog.warn(e);
        }
    }

    private void addPoi(PoiMoveRecord record) {
        level.getPoiManager().add(record.relativePos.offset(this.x_offset, this.y_offset, this.z_offset),
                record.poiType);
    }

    private void attemptRecovery(int x, int y, int z, BlockEntityMoveRecord moveRecord, Column c) {
        var pos = new BlockPos(x, y, z);
        var type = moveRecord.blockEntity().getType();
        AELog.debug("Trying to recover BE %s @ %s", BlockEntityType.getKey(type), pos);

        // attempt recovery, but do not reuse the same TE instance since we did destroy it
        var blockState = moveRecord.blockEntity().getBlockState();
        var recoveredEntity = BlockEntity.loadStatic(pos, blockState, moveRecord.savedData());
        if (recoveredEntity != null) {
            // We need to restore the block state too before re-setting the entity
            this.level.setBlock(pos, blockState, 3);
            c.c.addAndRegisterBlockEntity(recoveredEntity);
            this.level.sendBlockUpdated(pos, this.level.getBlockState(pos), this.level.getBlockState(pos), z);
        } else {
            AELog.warn("Failed to recover BE %s @ %s", BlockEntityType.getKey(type), pos);
        }
    }

    private void updateChunks() {

        LevelLightEngine lightManager = level.getLightEngine();

        // update shit..
        if (lightManager instanceof ThreadedLevelLightEngine serverLightManager) {
            for (int x = 0; x < this.cx_size; x++) {
                for (int z = 0; z < this.cz_size; z++) {
                    final LevelChunk c = this.myChunks[x][z];
                    serverLightManager.lightChunk(c, false);
                    c.setUnsaved(true);
                }
            }
        }

        // send shit...
        for (int x = 0; x < this.cx_size; x++) {
            for (int z = 0; z < this.cz_size; z++) {

                final LevelChunk c = this.myChunks[x][z];

                CompassService.updateArea(this.getLevel(), c);

                var cdp = Platform.getFullChunkPacket(c);
                level.getChunkSource().chunkMap.getPlayers(c.getPos(), false)
                        .forEach(spe -> spe.connection.send(cdp));
            }
        }

        // FIXME check if this makes any sense at all to send changes to players asap
        level.getChunkSource().tick(() -> false, false);
    }

    List<BlockPos> getUpdates() {
        return this.updates;
    }

    ServerLevel getLevel() {
        return this.level;
    }

    private static class BlockStorageData {
        public BlockState state;
    }

    private static class Column {
        private final int x;
        private final int z;

        private final LevelChunk c;
        private List<Integer> skipThese = null;
        private Int2ObjectMap<BlockState> savedBlockStates = null;

        public Column(LevelChunk chunk, int x, int z) {
            this.x = x;
            this.z = z;
            this.c = chunk;
        }

        private boolean doNotSkip(int y) {
            var blockState = getSection(y).getBlockState(this.x, SectionPos.sectionRelative(y), this.z);
            if (isBlacklisted(blockState)) {
                return false;
            }

            return this.skipThese == null || !this.skipThese.contains(y);
        }

        private void setSkip(int y) {
            if (this.skipThese == null) {
                this.skipThese = new ArrayList<>();
            }
            this.skipThese.add(y);
        }

        public LevelChunkSection getSection(int y) {
            return c.getSection(c.getSectionIndexFromSectionY(SectionPos.blockToSectionCoord(y)));
        }
    }

    private record BlockEntityMoveRecord(
            IBlockEntityMoveStrategy strategy,
            BlockEntity blockEntity,
            CompoundTag savedData,
            BlockPos pos,
            BlockState state) {
    }

    private record PoiMoveRecord(
            BlockPos relativePos,
            Holder<PoiType> poiType) {
    }
    
    // Helper record for parallel serialization
    private record SerializedBlockEntity(
            IBlockEntityMoveStrategy strategy,
            BlockEntity blockEntity,
            CompoundTag savedData,
            BlockPos pos,
            BlockState state,
            int sx,
            int sy,
            int sz,
            LevelChunkSection section,
            LevelChunk chunk) {
        SerializedBlockEntity(IBlockEntityMoveStrategy strategy, BlockEntity blockEntity, CompoundTag savedData,
                BlockPos pos, BlockState state, int sx, int sy, int sz, LevelChunk chunk) {
            this(strategy, blockEntity, savedData, pos, state, sx, sy, sz,
                    chunk.getSection(chunk.getSectionIndex(pos.getY())), chunk);
        }
    }

    /**
     * Checks if a block state is blacklisted from spatial storage movement.
     * Respects the AE2 spatial blacklist tag, custom tags, and specific blocks configured by the user.
     * Uses caching to avoid repeated lookups for the same block types.
     */
    private static boolean isBlacklisted(BlockState state) {
        Block block = state.getBlock();
        
        // Check cache first for frequently checked blocks (massive performance boost for large areas)
        Boolean cached = blacklistCache.get(block);
        if (cached != null) {
            return cached;
        }
        
        // Always check the AE2 spatial blacklist tag first (most common case)
        if (state.is(AETags.SPATIAL_BLACKLIST)) {
            blacklistCache.put(block, true);
            return true;
        }
        
        // Cache config references to avoid repeated method calls
        var config = AEConfig.instance();
        List<TagKey<Block>> customTags = config.getSpatialBlockTagsBlacklist();
        Set<Block> customBlocks = config.getSpatialBlocksBlacklist();

        // Check any custom configured tags
        for (var tag : customTags) {
            if (state.is(tag)) {
                blacklistCache.put(block, true);
                return true;
            }
        }

        // Check specific blocks configured by the user (now O(1) with HashSet)
        if (customBlocks.contains(block)) {
            blacklistCache.put(block, true);
            return true;
        }

        // Cache the negative result as well
        blacklistCache.put(block, false);
        return false;
    }
    
    /**
     * Clears the blacklist cache. Should be called when config is reloaded.
     */
    public static void clearBlacklistCache() {
        blacklistCache.clear();
        cacheVersion++;
    }
}
