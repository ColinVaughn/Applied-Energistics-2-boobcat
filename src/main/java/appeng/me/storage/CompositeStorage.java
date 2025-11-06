package appeng.me.storage;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

import net.minecraft.network.chat.Component;

import appeng.api.config.Actionable;
import appeng.api.networking.security.IActionSource;
import appeng.api.networking.ticking.TickRateModulation;
import appeng.api.stacks.AEKey;
import appeng.api.stacks.AEKeyType;
import appeng.api.stacks.KeyCounter;
import appeng.api.storage.MEStorage;
import appeng.core.localization.GuiText;

/**
 * Combines several ME storages that each handle only a given key-space.
 */
public class CompositeStorage implements MEStorage, ITickingMonitor {
    private final InventoryCache cache;

    private Map<AEKeyType, MEStorage> storages;

    private boolean forceCacheRebuild = true;
    
    // Track which key types have changed to avoid rebuilding all sub-storages
    private final Map<AEKeyType, Boolean> changedByType = new HashMap<>();

    public CompositeStorage(Map<AEKeyType, MEStorage> storages) {
        this.storages = storages;
        this.cache = new InventoryCache();
    }

    public void setStorages(Map<AEKeyType, MEStorage> storages) {
        this.storages = Objects.requireNonNull(storages);
    }

    @Override
    public boolean isPreferredStorageFor(AEKey what, IActionSource source) {
        var storage = storages.get(what.getType());
        return storage != null && storage.isPreferredStorageFor(what, source);
    }

    @Override
    public long insert(AEKey what, long amount, Actionable mode, IActionSource source) {
        var storage = storages.get(what.getType());
        var inserted = storage != null ? storage.insert(what, amount, mode, source) : 0;

        if (inserted > 0 && mode == Actionable.MODULATE) {
            forceCacheRebuild = true;
            changedByType.put(what.getType(), true);
        }

        return inserted;
    }

    @Override
    public long extract(AEKey what, long amount, Actionable mode, IActionSource source) {
        var storage = storages.get(what.getType());
        var extracted = storage != null ? storage.extract(what, amount, mode, source) : 0;

        if (extracted > 0 && mode == Actionable.MODULATE) {
            forceCacheRebuild = true;
            changedByType.put(what.getType(), true);
        }

        return extracted;
    }

    /**
     * Describes the types of storage represented by this object.
     */
    @Override
    public Component getDescription() {
        var types = Component.literal("");
        boolean first = true;
        for (var keyType : storages.keySet()) {
            if (!first) {
                types.append(", ");
            } else {
                first = false;
            }
            types.append(keyType.getDescription());
        }

        return GuiText.ExternalStorage.text(types);
    }

    @Override
    public TickRateModulation onTick() {
        // Early exit if nothing changed and no forced rebuild
        if (!forceCacheRebuild && changedByType.isEmpty()) {
            return TickRateModulation.SLOWER;
        }
        
        forceCacheRebuild = false;
        boolean changed = this.cache.update();
        changedByType.clear();
        
        if (changed) {
            return TickRateModulation.URGENT;
        } else {
            return TickRateModulation.SLOWER;
        }
    }

    @Override
    public void getAvailableStacks(KeyCounter out) {
        if (forceCacheRebuild || !changedByType.isEmpty()) {
            forceCacheRebuild = false;
            cache.update();
            changedByType.clear();
        }
        this.cache.getAvailableKeys(out);
    }

    private class InventoryCache {
        private KeyCounter frontBuffer = new KeyCounter();
        private KeyCounter backBuffer = new KeyCounter();
        // Track per-type caches to allow partial updates
        private final Map<AEKeyType, KeyCounter> typeBuffers = new HashMap<>();

        public boolean update() {
            // Flip back & front buffer and start building a new list
            var tmp = backBuffer;
            backBuffer = frontBuffer;
            frontBuffer = tmp;
            frontBuffer.reset();

            // Rebuild the front buffer - only update changed key types if not forcing full rebuild
            if (forceCacheRebuild || changedByType.isEmpty()) {
                // Full rebuild: clear all type buffers and rebuild from scratch
                typeBuffers.clear();
                for (var entry : storages.entrySet()) {
                    var typeBuffer = new KeyCounter();
                    entry.getValue().getAvailableStacks(typeBuffer);
                    typeBuffers.put(entry.getKey(), typeBuffer);
                    frontBuffer.addAll(typeBuffer);
                }
            } else {
                // Partial update: only rebuild changed types
                // First, add unchanged types from cache
                for (var entry : typeBuffers.entrySet()) {
                    if (!changedByType.containsKey(entry.getKey())) {
                        frontBuffer.addAll(entry.getValue());
                    }
                }
                // Then rebuild changed types
                for (var changedType : changedByType.keySet()) {
                    var storage = storages.get(changedType);
                    if (storage != null) {
                        var typeBuffer = new KeyCounter();
                        storage.getAvailableStacks(typeBuffer);
                        typeBuffers.put(changedType, typeBuffer);
                        frontBuffer.addAll(typeBuffer);
                    } else {
                        typeBuffers.remove(changedType);
                    }
                }
            }

            boolean changed = false;
            // Diff the front-buffer against the backbuffer
            for (var entry : frontBuffer) {
                var old = backBuffer.get(entry.getKey());
                if (old == 0 || old != entry.getLongValue()) {
                    changed = true;
                }
            }
            // Account for removals
            for (var oldEntry : backBuffer) {
                if (frontBuffer.get(oldEntry.getKey()) == 0) {
                    changed = true;
                }
            }

            frontBuffer.removeZeros();

            return changed;
        }

        public void getAvailableKeys(KeyCounter out) {
            out.addAll(frontBuffer);
        }

        public boolean contains(AEKey what) {
            return frontBuffer.get(what) > 0;
        }
    }
}
